package com.medianexus.orchestrator.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.medianexus.orchestrator.config.QasProperties;
import com.medianexus.orchestrator.integration.qas.QasClient;
import com.medianexus.orchestrator.integration.quark.QuarkDirectClient;
import com.medianexus.orchestrator.integration.smartstrm.SmartStrmWebhookClient;
import com.medianexus.orchestrator.mapper.*;
import com.medianexus.orchestrator.model.QuarkIngestTask;
import com.medianexus.orchestrator.model.User;
import java.util.List;
import org.junit.jupiter.api.Test;

class QuarkTaskCenterServiceTest {
    @Test
    void preservesAnimeInListFilterAndDetail() {
        AuthService auth = mock(AuthService.class);
        User user = new User();
        user.setId(42L);
        when(auth.requireCurrentUser()).thenReturn(user);
        QuarkIngestTask task = new QuarkIngestTask();
        task.setId("anime-task");
        task.setCreatedByUserId(user.getId());
        task.setMediaType("ANIME");
        task.setTitle("测试动漫");
        task.setStatus("FAILED");
        QuarkIngestTaskMapper tasks = mock(QuarkIngestTaskMapper.class);
        when(tasks.selectList(any())).thenReturn(List.of(task));
        when(tasks.selectById("anime-task")).thenReturn(task);
        QuarkIngestTaskChildMapper children = mock(QuarkIngestTaskChildMapper.class);
        QuarkTaskCenterRecorder recorder = mock(QuarkTaskCenterRecorder.class);
        SmartStrmWebhookClient webhook = mock(SmartStrmWebhookClient.class);
        QuarkTaskCenterService service = new QuarkTaskCenterService(auth, mock(UserMapper.class), tasks,
                mock(QuarkIngestTaskLogMapper.class), mock(QuarkIngestTaskAttemptMapper.class),
                children, mock(QuarkIngestTaskFileMapper.class), recorder,
                mock(QasClient.class), mock(QuarkDirectClient.class), webhook, new QasProperties());

        assertThat(service.listTasks(null, "ANIME", null, null, null, 1, 10).items())
                .singleElement().satisfies(item -> assertThat(item.productType()).isEqualTo("ANIME"));
        assertThat(service.listTasks(null, "SERIES", null, null, null, 1, 10).items()).isEmpty();
        assertThat(service.getTaskDetail("anime-task", 0).productType()).isEqualTo("ANIME");
        com.medianexus.orchestrator.model.QuarkIngestTaskChild child =
                new com.medianexus.orchestrator.model.QuarkIngestTaskChild();
        child.setId("anime-child");
        child.setStatus("FAILED");
        child.setTaskName("测试动漫 S01");
        child.setSourceUrl("https://pan.quark.cn/s/anime123");
        child.setSavePath("/Anime/测试动漫/Season 01");
        when(children.selectList(any())).thenReturn(List.of(child));
        when(recorder.createRetryAttempt(any(), any(), any())).thenReturn("retry-attempt");
        try {
            service.retry("anime-task", null);
            org.mockito.Mockito.verify(webhook, org.mockito.Mockito.timeout(2000))
                    .trigger("/Anime/测试动漫/Season 01", "ANIME");
        } finally {
            service.shutdownRetryExecutor();
        }
    }
}
