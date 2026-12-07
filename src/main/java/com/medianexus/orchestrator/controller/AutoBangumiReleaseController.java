package com.medianexus.orchestrator.controller;

import com.medianexus.orchestrator.common.response.ApiResponse;
import com.medianexus.orchestrator.service.AnimeMagnetIngestTaskService;
import com.medianexus.orchestrator.service.OrganizationRecoveryJournal;
import io.swagger.v3.oas.annotations.Operation;
import com.medianexus.orchestrator.config.AutoBangumiBridgeConfig;
import com.medianexus.orchestrator.service.AutoBangumiReleaseService;
import com.medianexus.orchestrator.service.AutoBangumiReleaseService.Request;
import com.medianexus.orchestrator.service.AutoBangumiReleaseService.Result;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/v1/integrations/autobangumi")
public class AutoBangumiReleaseController {
    private final AutoBangumiBridgeConfig config;
    private final AutoBangumiReleaseService releases;
    private final AnimeMagnetIngestTaskService ingestTasks;
    public AutoBangumiReleaseController(AutoBangumiBridgeConfig config, AutoBangumiReleaseService releases,
            AnimeMagnetIngestTaskService ingestTasks) {
        this.config = config; this.releases = releases; this.ingestTasks = ingestTasks;
    }
    @PostMapping("/releases")
    public Result accept(@RequestHeader(value="X-AutoBangumi-Key", required=false) String key, @RequestBody Request request) {
        config.authenticate(key);
        return releases.accept(request);
    }
    @GetMapping("/releases/{taskId}")
    public Result get(@RequestHeader(value="X-AutoBangumi-Key", required=false) String key, @PathVariable String taskId) {
        config.authenticate(key);
        return releases.get(taskId);
    }
    @Operation(summary = "管理员续接原 AutoBangumi 单集任务的已下载文件整理")
    @PostMapping("/releases/{taskId}/organization-recovery")
    public ApiResponse<OrganizationRecoveryJournal.RecoveryStatus> recoverOrganization(@PathVariable String taskId) {
        return ApiResponse.success(ingestTasks.recoverEpisodeOrganization(taskId));
    }
    @Operation(summary = "管理员续排原未提交下载的中断或准备失败单集")
    @PostMapping("/releases/{taskId}/download-recovery")
    public ApiResponse<String> resumeQueuedEpisode(@PathVariable String taskId) {
        return ApiResponse.success(ingestTasks.resumeQueuedEpisode(taskId));
    }

    @Operation(summary = "管理员核实单集冻结文件已全部落位，续接原交付")
    @PostMapping("/releases/{taskId}/confirm-files")
    public ApiResponse<OrganizationRecoveryJournal.RecoveryStatus> confirmFiles(@PathVariable String taskId) {
        return ApiResponse.success(ingestTasks.confirmEpisodeFiles(taskId));
    }

    @GetMapping("/rules/{ruleId}")
    public java.util.Map<String, Boolean> bound(@RequestHeader(value="X-AutoBangumi-Key", required=false) String key,
            @PathVariable String ruleId, @RequestParam String instanceId) {
        config.authenticate(key);
        releases.requireBound(instanceId, ruleId);
        return java.util.Map.of("bound", true);
    }
    // The global handler treats generic exceptions as 500; preserve the machine protocol's HTTP semantics locally.
    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<Failure> failure(ResponseStatusException exception) {
        return ResponseEntity.status(exception.getStatusCode()).body(new Failure("FAILED", exception.getReason()));
    }
    public record Failure(String disposition, String message) {}
}
