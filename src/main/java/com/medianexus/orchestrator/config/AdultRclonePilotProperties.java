package com.medianexus.orchestrator.config;

import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** Disabled by default; the administrator must provision the read-only mount and unscheduled SmartSTRM task. */
@ConfigurationProperties(prefix = "medianexus.adult-rclone-pilot")
public record AdultRclonePilotProperties(boolean enabled, List<String> downloadKeys, String mountRoot, String smartTaskId) {}
