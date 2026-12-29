package com.medianexus.orchestrator.config;

import com.medianexus.orchestrator.dto.books.BooksTask.Source;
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
                              @Min(500) int pollMs, boolean enabled, Set<Source> sources) {
    @ConstructorBinding public BooksProperties {
        sources = sources == null ? Set.of() : Set.copyOf(sources);
    }

    public boolean sourceEnabled(Source source) {
        return enabled && configured() && source != null && sources.contains(source);
    }

    public boolean configured() {
        return ("books-worker".equals(workerHost) || "127.0.0.1".equals(workerHost))
                && workerToken != null && workerToken.matches("[!-~]{32,512}");
    }

    @Override public String toString() { return "BooksProperties[configured=" + configured() + ", enabled=" + enabled + "]"; }
}
