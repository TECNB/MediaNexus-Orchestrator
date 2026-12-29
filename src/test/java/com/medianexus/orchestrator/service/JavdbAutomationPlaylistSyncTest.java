package com.medianexus.orchestrator.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.medianexus.orchestrator.controller.AdminJavdbAutomationController;
import java.lang.reflect.Method;
import java.util.Arrays;
import org.junit.jupiter.api.Test;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.web.bind.annotation.RequestMapping;

class JavdbAutomationPlaylistSyncTest {

    @Test
    void keepsDailyIngestWithoutPlaylistScheduleOrManualRoute() {
        // 仅隐藏按钮无法阻止旧页面或定时任务重建 Emby 公共清单。
        var jobs = Arrays.stream(JavdbAutomationService.class.getDeclaredMethods())
                .filter(method -> method.isAnnotationPresent(Scheduled.class))
                .map(Method::getName).toList();
        assertThat(jobs).containsExactly("runScheduledIfDue");

        var paths = Arrays.stream(AdminJavdbAutomationController.class.getDeclaredMethods())
                .map(method -> AnnotatedElementUtils.findMergedAnnotation(method, RequestMapping.class))
                .filter(java.util.Objects::nonNull)
                .flatMap(mapping -> Arrays.stream(mapping.path())).toList();
        assertThat(paths).contains("/runs", "/runs/dry-run")
                .noneMatch(path -> path.contains("playlist"));
    }
}
