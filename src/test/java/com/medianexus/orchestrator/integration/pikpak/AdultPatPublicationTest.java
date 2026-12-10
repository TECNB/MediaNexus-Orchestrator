package com.medianexus.orchestrator.integration.pikpak;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.medianexus.orchestrator.integration.openlist.OpenListClient.OfflineDirectory;
import com.medianexus.orchestrator.integration.pikpak.PikPakPatClient.FileEntry;
import com.medianexus.orchestrator.service.MovieSeriesFileRenameService;
import com.medianexus.orchestrator.service.OrganizationVerificationException;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class AdultPatPublicationTest {
    @Test void lostMoveReceiptRecoversFrozenIdWithoutReplayingMove() throws Exception {
        var pat = mock(PikPakPatClient.class);
        var publisher = new AdultPatPublication(pat, new MovieSeriesFileRenameService());
        String target = "/pikpak/Media/Adult/JAV/1.1";
        String staging = target + "/adult-task-test";
        String file = "ABC-123.mp4";
        long size = 200_000_000L;
        var original = new FileEntry("video", file, "staging", size, false, "content");
        var moved = new FileEntry("video", file, "target", size, false, "content");
        when(pat.offlineDirectory(target)).thenReturn(new OfflineDirectory("adult", "/", target));
        when(pat.directoryId(target)).thenReturn("target");
        when(pat.sameAccount(target, staging)).thenReturn(true);
        when(pat.children(staging)).thenReturn(List.of(original));
        when(pat.children(target)).thenReturn(List.of());
        when(pat.fileAtPath(staging + "/" + file)).thenReturn(original);
        when(pat.fileById(target, "video")).thenReturn(original);
        doThrow(new IllegalStateException("reply lost")).when(pat).move(target, "video", "target");
        var plan = publisher.capture(staging, target);
        var progress = new AtomicReference<>(new AdultPatPublication.Progress(plan, 0, false));
        assertThatThrownBy(() -> publisher.resume(progress.get(), progress::set)).isInstanceOf(OrganizationVerificationException.class);
        assertThat(progress.get().sent()).isTrue();
        var json = new ObjectMapper();
        var recovered = new AdultPatPublication(pat, new MovieSeriesFileRenameService());
        var saved = json.readValue(json.writeValueAsString(progress.get()), AdultPatPublication.Progress.class);
        assertThatThrownBy(() -> recovered.resume(saved, progress::set)).isInstanceOf(OrganizationVerificationException.class);
        when(pat.fileById(target, "video")).thenReturn(moved);
        when(pat.fileAtPath(target + "/" + file)).thenReturn(moved);
        recovered.resume(saved, progress::set);
        assertThat(progress.get().completed()).isEqualTo(1);
        assertThat(progress.get().plan().videos()).containsExactly(new AdultPatPublication.Video(target + "/" + file, size, "video", "content"));
        verify(pat, times(1)).move(target, "video", "target");
        verify(pat, never()).trashById(anyString(), anyString());
    }
}
