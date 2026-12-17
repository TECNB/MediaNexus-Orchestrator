package com.medianexus.orchestrator.service;

import static com.medianexus.orchestrator.service.TaskReminders.Source.MAGNET;
import static com.medianexus.orchestrator.service.TaskReminders.Source.QUARK;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.*;

import com.medianexus.orchestrator.common.exception.BusinessException;
import com.medianexus.orchestrator.dto.taskcenter.response.OpenListIngestTaskCenterItemResponse;
import com.medianexus.orchestrator.dto.taskcenter.response.OpenListIngestTaskCenterListResponse;
import com.medianexus.orchestrator.dto.taskcenter.response.QuarkTaskCenterItemResponse;
import com.medianexus.orchestrator.mapper.TaskReminderReadMapper;
import com.medianexus.orchestrator.model.User;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

class TaskRemindersTest {
    @Test
    void subtitleReminderUsesOwnerAndSeason() {
        var auth = mock(AuthService.class);
        var user = new User();
        user.setId(42L);
        when(auth.requireCurrentUser()).thenReturn(user);
        var magnet = mock(OpenListIngestTaskCenterService.class);
        var page = mock(OpenListIngestTaskCenterListResponse.class);
        when(magnet.listOpenListIngestTasks("NEEDS_ATTENTION","ALL","ALL",null,1,Integer.MAX_VALUE)).thenReturn(page);
        var followup = mock(SubtitleFollowup.class);
        var job = new com.medianexus.orchestrator.mapper.SubtitleFollowupMapper.Job(
                "series","x",42,"Show & More",2,"MANUAL","待处理","123",java.time.LocalDateTime.now(), "SERIES");
        when(followup.reminders(42L)).thenReturn(List.of(job));
        var reads = mock(TaskReminderReadMapper.class);
        var service = new TaskReminders(auth, magnet, mock(QuarkTaskCenterService.class), reads, followup);
        var earlier = mock(OpenListIngestTaskCenterItemResponse.class);
        when(earlier.updatedAt()).thenReturn(job.updatedAt().minusMinutes(1));
        when(earlier.display()).thenReturn(new com.medianexus.orchestrator.dto.taskcenter.response.IngestDisplay("WAITING","CREATE"));
        when(page.items()).thenReturn(java.util.Collections.nCopies(201, earlier));
        var row = service.list(MAGNET,1).items().get(0);
        assertThat(((TaskReminders.SubtitleNotice) row.task()).detailPath())
                .isEqualTo("/subtitles?type=tv&q=Show+%26+More&work=123&season=2");
        service.mark(MAGNET,row.key());
        verify(reads).mark(42L, List.of(row.key()));
        when(page.items()).thenReturn(List.of());
        user.setId(43L);
        assertThat(service.list(MAGNET,1).total()).isZero();
    }

    @Test
    void marksOnlyVisibleVersionsAcrossSourcesAndPagesForCurrentAccount() {
        AuthService auth = mock(AuthService.class);
        User user = new User();
        user.setId(42L);
        when(auth.requireCurrentUser()).thenReturn(user);
        var magnet = mock(OpenListIngestTaskCenterService.class);
        var quark = mock(QuarkTaskCenterService.class);
        var reads = mock(TaskReminderReadMapper.class);
        Set<String> seen = new HashSet<>();
        when(reads.keys(42L)).thenReturn(seen);
        doAnswer(call -> {
            assertThat(call.<Long>getArgument(0)).isEqualTo(42L);
            seen.addAll(call.<List<String>>getArgument(1));
            return null;
        }).when(reads).mark(anyLong(), anyList());

        var task = mock(OpenListIngestTaskCenterItemResponse.class);
        when(task.detailPath()).thenReturn("/tasks/series/1");
        when(task.stage()).thenReturn("replace_confirm");
        var page = mock(OpenListIngestTaskCenterListResponse.class);
        when(page.items()).thenReturn(List.of(task));
        when(magnet.listOpenListIngestTasks("NEEDS_ATTENTION", "ALL", "ALL", null, 1, Integer.MAX_VALUE))
                .thenReturn(page);
        var tasks = IntStream.range(0, 12).mapToObj(id -> {
            var item = mock(QuarkTaskCenterItemResponse.class);
            when(item.detailPath()).thenReturn("/tasks/quark/" + id);
            return item;
        }).toList();
        when(quark.attentionItems()).thenReturn(tasks);
        var service = new TaskReminders(auth, magnet, quark, reads, mock(SubtitleFollowup.class));
        String key = service.list(MAGNET, 1).items().get(0).key();
        service.mark(MAGNET, key);
        assertThat(service.list(MAGNET, 1).unread()).isZero();
        assertThat(service.list(MAGNET, 1).total()).isOne();
        when(task.stage()).thenReturn("missing_confirm");
        assertThatThrownBy(() -> service.mark(MAGNET, key)).isInstanceOf(BusinessException.class);
        assertThat(service.list(MAGNET, 1).unread()).isOne();
        service.mark(QUARK, service.list(QUARK, 1).items().get(0).key());
        assertThat(service.list(QUARK, 1).items()).noneMatch(TaskReminders.Entry::read);
        service.markAll();
        assertThat(service.list(QUARK, 2).items()).hasSize(2).allMatch(TaskReminders.Entry::read);
        assertThat(service.list(QUARK, 1).unread()).isZero();
        assertThat(service.list(MAGNET, 1).unread()).isZero();
        user.setId(43L);
        assertThat(service.list(QUARK, 1).unread()).isEqualTo(12);
    }
}
