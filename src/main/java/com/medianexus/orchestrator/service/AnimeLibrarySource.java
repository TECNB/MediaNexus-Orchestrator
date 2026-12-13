package com.medianexus.orchestrator.service;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.swagger.v3.oas.annotations.media.Schema;

@Schema(description = "有逐集交付证据的媒体库来源")
public record AnimeLibrarySource(int episode,
                                 @Schema(description = "MANUAL 手动或 SEASON 整季") String source,
                                 @JsonProperty("task_id") String taskId) {}
