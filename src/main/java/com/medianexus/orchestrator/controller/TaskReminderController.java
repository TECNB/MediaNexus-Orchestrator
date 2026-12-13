package com.medianexus.orchestrator.controller;

import com.medianexus.orchestrator.common.response.ApiResponse;
import com.medianexus.orchestrator.service.TaskReminders;
import com.medianexus.orchestrator.service.TaskReminders.Source;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Pattern;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@Validated
@RestController
@RequestMapping("/api/v1/task-center/reminders")
@Tag(name = "任务提醒")
public class TaskReminderController {
    private final TaskReminders reminders;

    public TaskReminderController(TaskReminders reminders) {
        this.reminders = reminders;
    }

    @GetMapping("/{source}")
    @Operation(summary = "按来源查看当前账号的任务提醒和未读数量")
    public ApiResponse<TaskReminders.Page> list(@PathVariable Source source,
                                                @RequestParam(defaultValue = "1") @Min(1) int page) {
        return ApiResponse.success(reminders.list(source, page));
    }

    @PostMapping("/{source}/{key}/read")
    @Operation(summary = "标记当前版本的单条提醒为已读")
    public ApiResponse<Void> mark(@PathVariable Source source, @PathVariable @Pattern(regexp = "[0-9a-f]{64}") String key) {
        reminders.mark(source, key);
        return ApiResponse.success();
    }

    @PostMapping("/read-all")
    @Operation(summary = "将当前账号可见的全部待处理提醒标记为已读，不改变任务状态")
    public ApiResponse<Void> markAll() {
        reminders.markAll();
        return ApiResponse.success();
    }
}
