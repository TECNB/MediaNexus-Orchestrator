package com.medianexus.orchestrator.config;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;
import org.springframework.validation.annotation.Validated;

import java.util.Set;

@Validated
@ConfigurationProperties("medianexus.books")
public record BooksProperties(String workerHost, @Min(1) @Max(65535) int workerPort, String workerToken,
                              @Min(1) @Max(120) int querySeconds, @Min(1) @Max(1800) int stageSeconds,
                              @Min(500) int pollMs, boolean readOnly, Set<BrowserSource> browserSources,
                              boolean kxoManualIngest) {
    public enum BrowserSource { KXO, ZLIBRARY }

    @ConstructorBinding public BooksProperties {
        browserSources = browserSources == null ? Set.of() : Set.copyOf(browserSources);
    }

    public BooksProperties(String workerHost, int workerPort, String workerToken, int querySeconds, int stageSeconds,
                           int pollMs, boolean readOnly, Set<BrowserSource> browserSources) {
        this(workerHost, workerPort, workerToken, querySeconds, stageSeconds, pollMs, readOnly, browserSources, false);
    }

    public boolean manualMangaEnabled() {
        return readOnly && kxoManualIngest && configured() && browserSources.contains(BrowserSource.KXO);
    }

    public boolean configured() {
        return ("books-worker".equals(workerHost) || "127.0.0.1".equals(workerHost))
                && workerToken != null && workerToken.matches("[!-~]{32,512}");
    }

    @Override public String toString() { return "BooksProperties[configured=" + configured() + "]"; }
}
