package com.medianexus.orchestrator.controller;

import com.medianexus.orchestrator.common.response.ApiResponse;
import com.medianexus.orchestrator.service.AuthService;
import com.medianexus.orchestrator.service.SubtitleFollowup;
import com.medianexus.orchestrator.service.TaskReminders;
import com.medianexus.orchestrator.service.SubtitleLibrary.ManualSelection;
import com.medianexus.orchestrator.mapper.SubtitleFollowupMapper.Job;
import io.swagger.v3.oas.annotations.Operation;
import org.springframework.web.bind.annotation.*;
import java.util.Locale;
import java.time.LocalDateTime;
import com.fasterxml.jackson.annotation.JsonProperty;

@RestController
@RequestMapping("/api/v1/task-center/subtitles")
public class SubtitleFollowupController {
    private final AuthService auth;
    private final SubtitleFollowup followup;

    public SubtitleFollowupController(AuthService auth, SubtitleFollowup followup) {
        this.auth = auth;
        this.followup = followup;
    }

    public record Progress(String state, String message, String path,
                           @JsonProperty("updated_at") LocalDateTime updatedAt) {}

    @GetMapping("/{kind}/{id}")
    @Operation(summary = "查询磁力入库后的独立字幕处理进度")
    public ApiResponse<Progress> progress(@PathVariable String kind, @PathVariable String id) {
        var job = visibleJob(kind, id);
        if (job == null) return ApiResponse.success(null);
        return ApiResponse.success(new Progress(job.state().startsWith("PROBE") ? "WAITING" : job.state(),
                job.message(), TaskReminders.subtitlePath(job), job.updatedAt()));
    }

    @GetMapping("/{kind}/{id}/manual")
    @Operation(summary = "按已交付作品定位当前账号可见的手动配对候选")
    public ApiResponse<ManualSelection> manual(@PathVariable String kind, @PathVariable String id,
            @RequestParam String type) {
        var job = visibleJob(kind, id);
        if (job == null || !"MANUAL".equals(job.state())) return ApiResponse.success(null);
        return ApiResponse.success(followup.manualSelection(job, type));
    }

    private Job visibleJob(String kind, String id) {
        var user = auth.requireCurrentUser();
        var job = followup.get(kind.toLowerCase(Locale.ROOT), id);
        return job != null && (job.owner() == user.getId() || "ADMIN".equalsIgnoreCase(user.getRole())) ? job : null;
    }
}
