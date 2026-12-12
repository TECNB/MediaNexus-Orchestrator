package com.medianexus.orchestrator.service;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.medianexus.orchestrator.integration.openlist.*;
import com.medianexus.orchestrator.mapper.*;
import com.medianexus.orchestrator.model.AdultMagnetIngestTask;
import com.medianexus.orchestrator.service.settings.targets.IngestTargetRegistry;
import java.time.LocalDateTime;
import java.util.*;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.Test;

class StrmDeliveryRecoveryTest {
    final AuthService auth = mock(AuthService.class);
    final AdultMagnetIngestTaskMapper tasks = mock(AdultMagnetIngestTaskMapper.class);
    final AdultMagnetIngestTaskLogMapper logs = mock(AdultMagnetIngestTaskLogMapper.class);
    final JavMetadataQueueMapper metadata = mock(JavMetadataQueueMapper.class);
    final IngestTargetRegistry targets = mock(IngestTargetRegistry.class);
    final OpenListClient openList = mock(OpenListClient.class);
    final StrmDeliveryService delivery = mock(StrmDeliveryService.class);
    final StrmDeliveryRecovery recovery = new StrmDeliveryRecovery(auth, tasks, logs, metadata, targets, openList, delivery);

    AdultMagnetIngestTask fixture() {
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), "test"), AdultMagnetIngestTask.class);
        var task = new AdultMagnetIngestTask(); task.setId("batch"); task.setStatus("SUCCEEDED");
        task.setCategory("JAV"); task.setTargetPath("/pikpak/Adult/JAV/12.1"); task.setFailedCount(0);
        when(tasks.selectById("batch")).thenReturn(task);
        when(targets.bindingForPath("ADULT", task.getTargetPath())).thenReturn(Optional.of(
                new IngestTargetRegistry.CategoryBinding("old", "old", "ADULT", "/pikpak/Adult", "uuid", "{}", "/strm/Adult", "library")));
        when(metadata.targetsForTask("batch")).thenReturn(List.of(new JavMetadataQueueMapper.TargetRow(
                "target", "source", "/strm/Adult/JAV/12.1/HMN-623.strm", "FAILED", 0, null, LocalDateTime.now())));
        when(tasks.update(any(com.baomidou.mybatisplus.core.conditions.Wrapper.class))).thenReturn(1);
        return task;
    }

    @Test void resumesOnlyRegisteredFormalVideoWithoutDownloadingOrMoving() {
        fixture();
        when(openList.listFiles("/pikpak/Adult/JAV/12.1", true)).thenReturn(List.of(
                new OpenListFileInfo("HMN-623.mp4", 7_543_852_206L, false, "/pikpak/Adult/JAV/12.1")));
        recovery.recoverAdult("batch");
        verify(auth).requireAdminUser();
        verify(delivery).resume("ADULT", "/pikpak/Adult/JAV/12.1", List.of(
                new StrmDeliveryService.Video("/pikpak/Adult/JAV/12.1/HMN-623.mp4", 7_543_852_206L)),
                new StrmDeliveryService.Completion("adult", "batch", "SUCCEEDED", 0, 0));
        verify(metadata).recoverFailedTask("batch");
        verify(metadata).recoverFailedSources("batch");
        verify(openList).listFiles("/pikpak/Adult/JAV/12.1", true);
        verifyNoMoreInteractions(openList);
    }

    @Test void stagedAdultResumesSavedManifestWithoutScanningLegacyFiles() {
        var task = fixture();
        task.setSourceType("MANUAL_MAGNET");
        task.setStatus("FAILED");
        task.setStage("delivery_failed");
        when(tasks.selectCount(any())).thenReturn(1L);
        when(delivery.status("adult", "batch")).thenReturn("FAILED");
        recovery.recoverAdult("batch");
        verify(delivery).resumeSaved("adult", "batch");
        verify(metadata, never()).targetsForTask(any());
        verifyNoInteractions(openList, targets);
    }

    @Test void resumesLtxSuffixedFormalVideoWithoutRenaming() {
        fixture();
        when(openList.listFiles("/pikpak/Adult/JAV/12.1", true)).thenReturn(List.of(
                new OpenListFileInfo("HMN-623.mp4 LTX", 7_543_852_206L, false, "/pikpak/Adult/JAV/12.1")));
        recovery.recoverAdult("batch");
        verify(delivery).resume("ADULT", "/pikpak/Adult/JAV/12.1", List.of(
                new StrmDeliveryService.Video("/pikpak/Adult/JAV/12.1/HMN-623.mp4 LTX", 7_543_852_206L)),
                new StrmDeliveryService.Completion("adult", "batch", "SUCCEEDED", 0, 0));
        verify(openList).listFiles("/pikpak/Adult/JAV/12.1", true);
        verifyNoMoreInteractions(openList);
    }

    @Test void unsupportedCompoundSuffixCannotStartRecovery() {
        fixture();
        when(openList.listFiles("/pikpak/Adult/JAV/12.1", true)).thenReturn(List.of(
                new OpenListFileInfo("HMN-623.mp4.exe", 7_543_852_206L, false, "/pikpak/Adult/JAV/12.1")));
        assertThatThrownBy(() -> recovery.recoverAdult("batch")).hasMessageContaining("正式视频缺失");
        verifyNoInteractions(delivery);
        verify(tasks, never()).update(any(com.baomidou.mybatisplus.core.conditions.Wrapper.class));
    }

    @Test void missingFormalVideoCannotStartRecoveryOrChangeTask() {
        fixture(); when(openList.listFiles(anyString(), eq(true))).thenReturn(List.of());
        assertThatThrownBy(() -> recovery.recoverAdult("batch")).hasMessageContaining("正式视频缺失");
        verifyNoInteractions(delivery); verify(tasks, never()).update(any(com.baomidou.mybatisplus.core.conditions.Wrapper.class));
    }

    @Test void activeTaskCannotStartRecovery() {
        fixture().setStatus("DOWNLOADING");
        assertThatThrownBy(() -> recovery.recoverAdult("batch")).hasMessageContaining("仍在执行");
        verifyNoInteractions(openList, delivery);
    }
}
