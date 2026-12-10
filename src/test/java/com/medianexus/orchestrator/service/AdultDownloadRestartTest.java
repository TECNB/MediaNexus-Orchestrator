package com.medianexus.orchestrator.service;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.medianexus.orchestrator.config.OpenListProperties;
import com.medianexus.orchestrator.integration.openlist.OpenListClient;
import com.medianexus.orchestrator.mapper.AdultMagnetIngestTaskMapper;
import com.medianexus.orchestrator.model.AdultMagnetIngestTask;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

class AdultDownloadRestartTest {
    @Test void ordinaryRestartNeverTakesOwnershipOfLtxTasks() {
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), "adult"), AdultMagnetIngestTask.class);
        var tasks = mock(AdultMagnetIngestTaskMapper.class);
        var client = mock(OpenListClient.class);
        var service = new AdultMagnetIngestService(tasks, null, client,
                new OpenListProperties(), null, null, null, new com.fasterxml.jackson.databind.ObjectMapper(), null);
        ReflectionTestUtils.setField(service, "tablesReady", true);
        try (var scheduler = new OfflineIngestScheduler(client)) {
            ReflectionTestUtils.setField(service, "offlineScheduler", scheduler);
            service.markUnfinishedTasksInterrupted();
            verify(tasks).selectList(argThat(query -> {
                String sql = query.getSqlSegment();
                return sql.contains("source_type <>") && ((com.baomidou.mybatisplus.core.conditions.AbstractWrapper<?, ?, ?>) query)
                        .getParamNameValuePairs().containsValue("LTX");
            }));
            verify(tasks).update(any(com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper.class));
            verifyNoInteractions(client);
        }
    }

    @Test void restartKeepsConflictingAdultResourcesAndDoesNotPauseOtherDates() {
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), "adult"), AdultMagnetIngestTask.class);
        var tasks = mock(AdultMagnetIngestTaskMapper.class);
        var client = mock(OpenListClient.class);
        when(client.offlineDirectoryForPath(anyString())).thenAnswer(call ->
                new OpenListClient.OfflineDirectory("account", "/", call.getArgument(0)));
        var service = new AdultMagnetIngestService(tasks, null, client,
                new OpenListProperties(), null, null, null, new com.fasterxml.jackson.databind.ObjectMapper(), null);
        ReflectionTestUtils.setField(service, "tablesReady", true);
        try (var scheduler = new OfflineIngestScheduler(client)) {
            ReflectionTestUtils.setField(service, "offlineScheduler", scheduler);
            service.markUnfinishedTasksInterrupted();
            assertThat(scheduler.alternativeReleaseAvailable("/adult/old-day", "original-hash")).isTrue();
            var original = new AdultMagnetIngestTask();
            original.setId("original"); original.setStatus("DOWNLOADING");
            original.setTargetPath("/adult/old-day"); original.setMagnetHashes("original-hash\nsecond-hash");
            when(tasks.selectList(any())).thenReturn(java.util.List.of(original));
            service.markUnfinishedTasksInterrupted();
            assertThat(scheduler.alternativeReleaseAvailable("/adult/old-day", "another")).isFalse();
            assertThat(scheduler.alternativeReleaseAvailable("/adult/new-day", "second-hash")).isFalse();
            assertThat(scheduler.alternativeReleaseAvailable("/adult/new-day", "another")).isTrue();
            verify(client, never()).cancelOfflineTask(anyString());
        }
    }
}
