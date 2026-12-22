package com.medianexus.orchestrator.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

import com.medianexus.orchestrator.dto.taskcenter.response.IngestDisplay;
import com.medianexus.orchestrator.model.AdultMagnetIngestTask;
import com.medianexus.orchestrator.model.AdultMagnetIngestTaskLog;
import com.medianexus.orchestrator.mapper.AdultMagnetIngestTaskLogMapper;
import com.medianexus.orchestrator.mapper.AdultMagnetIngestTaskMapper;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class ForumTaskLedgerTest {

    @Test
    void projectsForumLifecycleToAdultTaskAndDeduplicatesSameStagePolls() {
        com.baomidou.mybatisplus.core.metadata.TableInfoHelper.initTableInfo(
                new org.apache.ibatis.builder.MapperBuilderAssistant(
                        new com.baomidou.mybatisplus.core.MybatisConfiguration(), ""),
                AdultMagnetIngestTask.class);
        var taskMapper = mock(AdultMagnetIngestTaskMapper.class);
        var logMapper = mock(AdultMagnetIngestTaskLogMapper.class);
        var ledger = new ForumTaskLedger(taskMapper, logMapper);

        var plan = new ForumDelivery.Plan();
        var src = new ForumDelivery.Source();
        src.task = "pat:adult:abc123";
        plan.sources = List.of(src);
        plan.directory = "/Media/Adult/Other/色花堂/2026-12-21/示例合集";
        plan.videos = List.of(
                new ForumDelivery.Video("/MediaNexus-Forum95/42/a.mp4", "id1", 100L, "g1", "01.mp4"),
                new ForumDelivery.Video("/MediaNexus-Forum95/42/b.mp4", "id2", 200L, "g2", "02.mp4")
        );

        String id = ForumTaskLedger.taskId(42L);
        when(taskMapper.selectById(id)).thenReturn(null);
        ledger.sync(42L, "D2026-12-21_2026-12-21", true, "2026-12-21", "示例合集", "WORK", "云端离线 1/1", "", plan);

        var inserted = ArgumentCaptor.forClass(AdultMagnetIngestTask.class);
        verify(taskMapper).insert(inserted.capture());
        assertThat(inserted.getValue().getSourceType()).isEqualTo("SEHUATANG");
        assertThat(inserted.getValue().getMagnetHashes()).isNotBlank();
        assertThat(inserted.getValue().getStatus()).isEqualTo("DOWNLOADING");
        assertThat(inserted.getValue().getStage()).isEqualTo("FORUM_DOWNLOADING");
        assertThat(inserted.getValue().getSubmittedCount()).isEqualTo(1);
        verify(logMapper, times(1)).insert(any(AdultMagnetIngestTaskLog.class));

        // Same status/stage poll updates the task without inserting duplicate log noise
        when(taskMapper.selectById(id)).thenReturn(inserted.getValue());
        ledger.sync(42L, "D2026-12-21_2026-12-21", true, "2026-12-21", "示例合集", "WORK", "云端离线 1/1", "", plan);
        verify(logMapper, times(1)).insert(any(AdultMagnetIngestTaskLog.class));

        // Transition to DONE writes a new log entry and marks succeeded
        ledger.sync(42L, "D2026-12-21_2026-12-21", true, "2026-12-21", "示例合集", "DONE", "封面与评分", "已核对 2 个视频", plan);
        verify(logMapper, times(2)).insert(any(AdultMagnetIngestTaskLog.class));
    }

    @Test
    void mapsForumStagesToTaskCenterDisplaySteps() {
        assertThat(IngestDisplay.of("PENDING", "FORUM_QUEUED")).isEqualTo(new IngestDisplay("RUNNING", "CREATE"));
        assertThat(IngestDisplay.of("DOWNLOADING", "FORUM_DOWNLOADING")).isEqualTo(new IngestDisplay("RUNNING", "DOWNLOAD"));
        assertThat(IngestDisplay.of("ORGANIZING", "FORUM_ORGANIZING")).isEqualTo(new IngestDisplay("RUNNING", "ORGANIZE"));
        assertThat(IngestDisplay.of("ORGANIZING", "FORUM_EMBY")).isEqualTo(new IngestDisplay("RUNNING", "DELIVER"));
        assertThat(IngestDisplay.of("SUCCEEDED", "FORUM_DONE")).isEqualTo(new IngestDisplay("DONE", "FINISH"));
        assertThat(IngestDisplay.of("FAILED", "FORUM_ORGANIZING")).isEqualTo(new IngestDisplay("ERROR", "ORGANIZE"));
    }
}
