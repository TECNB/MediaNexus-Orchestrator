package com.medianexus.orchestrator.controller;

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
    public AutoBangumiReleaseController(AutoBangumiBridgeConfig config, AutoBangumiReleaseService releases) {
        this.config = config; this.releases = releases;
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
