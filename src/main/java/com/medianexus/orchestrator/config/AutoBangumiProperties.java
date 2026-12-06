package com.medianexus.orchestrator.config;

import jakarta.validation.constraints.NotNull;
import java.time.Duration;
import org.hibernate.validator.constraints.time.DurationMin;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/** AutoBangumi native API credentials; never exposed to a browser. */
@Validated
@ConfigurationProperties(prefix = "medianexus.auto-bangumi")
public class AutoBangumiProperties {
    private String baseUrl;
    private String apiToken;
    private String downloaderId;
    @NotNull @DurationMin(seconds = 1)
    private Duration timeout;
    public String getBaseUrl() { return baseUrl; }
    public void setBaseUrl(String value) { baseUrl = value; }
    public String getApiToken() { return apiToken; }
    public void setApiToken(String value) { apiToken = value; }
    public String getDownloaderId() { return downloaderId; }
    public void setDownloaderId(String value) { downloaderId = value; }
    public Duration getTimeout() { return timeout; }
    public void setTimeout(Duration value) { timeout = value; }
}
