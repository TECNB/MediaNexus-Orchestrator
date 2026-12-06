package com.medianexus.orchestrator.integration.pikpak;

import com.medianexus.orchestrator.config.CloudDrive2Properties;
import com.medianexus.orchestrator.service.organization.DurableLibraryOrganizer.*;
import com.medianexus.orchestrator.service.organization.LibraryOrganizationPlan;
import com.medianexus.orchestrator.service.settings.targets.IngestTargetRegistry;
import com.medianexus.orchestrator.integration.openlist.OpenListClient.OfflineDirectory;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class PikPakLibraryOrganizerTest {
    final PikPakPatClient pat = mock(PikPakPatClient.class);
    final IngestTargetRegistry targets = mock(IngestTargetRegistry.class);
    final CloudDrive2Properties properties = new CloudDrive2Properties();
    final LibraryOrganizationPlan plan = new LibraryOrganizationPlan("/pikpak/Media", List.of(
            new LibraryOrganizationPlan.RenameOperation("/pikpak/Media/sub/old.mkv", "new.mkv")),
            List.of(new LibraryOrganizationPlan.MoveOperation("/pikpak/Media/sub/new.mkv", "/pikpak/Media")),
            List.of(), Set.of("new.mkv"), Set.of());
    final PikPakLibraryOrganizer organizer = new PikPakLibraryOrganizer(pat, targets, properties);
    PikPakLibraryOrganizerTest() {
        when(pat.matches(anyString())).thenReturn(true);
        when(pat.sameAccount(anyString(), anyString())).thenReturn(true);
        when(pat.offlineDirectory(anyString())).thenReturn(new OfflineDirectory("real-account", "/", "/Media"));
        when(pat.directoryId("/pikpak/Media")).thenReturn("target");
        when(pat.directoryId("/pikpak/Media/sub")).thenReturn("source");
        when(pat.fileAtPath("/pikpak/Media/sub/old.mkv")).thenReturn(file("old.mkv", "source"));
        when(targets.organizationNamespaceProof()).thenReturn("registry");
        when(targets.matchesOrganizationNamespaceProof("registry")).thenReturn(true);
        when(targets.toCloudDrivePath(anyString(), anyString(), anyString())).thenAnswer(c -> "/cloud" + c.getArgument(0));
    }
    PikPakPatClient.FileEntry file(String name, String parent) { return new PikPakPatClient.FileEntry("id", name, parent, 42, false, ""); }

    @Test void normalRenameAndMoveCommitSentBeforeEachWriteWithoutCd2() {
        Snapshot snapshot = organizer.capture(plan);
        Map<String, ActionState> actions = new LinkedHashMap<>();
        when(pat.fileById(anyString(), eq("id"))).thenReturn(file("old.mkv", "source"));
        doAnswer(c -> { assertThat(actions).containsValue(ActionState.SENT); when(pat.fileById(anyString(), eq("id"))).thenReturn(file("new.mkv", "source")); return null; })
                .when(pat).rename(anyString(), eq("id"), eq("new.mkv"));
        doAnswer(c -> { assertThat(actions.values()).contains(ActionState.SENT); when(pat.fileById(anyString(), eq("id"))).thenReturn(file("new.mkv", "target")); return null; })
                .when(pat).move(anyString(), eq("id"), eq("target"));
        organizer.resume(snapshot, actions, actions::put);
        assertThat(actions.values()).containsOnly(ActionState.DONE);
        assertThat(snapshot.cloudPaths()).containsKey("/pikpak/Media/new.mkv");
        verify(pat).rename(anyString(), eq("id"), eq("new.mkv"));
        verify(pat).move(anyString(), eq("id"), eq("target"));
        verify(pat, times(3)).fileById(anyString(), eq("id"));
        verify(pat, times(3)).offlineDirectory(anyString());
    }

    @Test void unknownRenameIsNeverResentEvenWhenOriginalIdIsStillAtSource() {
        Snapshot snapshot = organizer.capture(plan);
        Map<String, ActionState> actions = new LinkedHashMap<>();
        when(pat.fileById(anyString(), eq("id"))).thenReturn(file("old.mkv", "source"));
        doThrow(new IllegalStateException("timeout")).when(pat).rename(anyString(), anyString(), anyString());
        assertThatThrownBy(() -> organizer.resume(snapshot, actions, actions::put)).isInstanceOf(RuntimeException.class);
        assertThatThrownBy(() -> organizer.resume(snapshot, actions, actions::put)).isInstanceOf(RuntimeException.class);
        verify(pat, times(1)).rename(anyString(), anyString(), anyString());
        verify(pat, never()).move(anyString(), anyString(), anyString());
        when(pat.fileById(anyString(), eq("id"))).thenReturn(file("new.mkv", "target"));
        organizer.resume(snapshot, actions, actions::put);
        verify(pat, never()).move(anyString(), anyString(), anyString());
    }

    @Test void pendingMoveCannotReuseThePreWriteLocationOnRecovery() {
        Snapshot snapshot = organizer.capture(plan);
        Map<String, ActionState> actions = new LinkedHashMap<>();
        when(pat.fileById(anyString(), eq("id"))).thenReturn(file("old.mkv", "source"));
        doAnswer(c -> { when(pat.fileById(anyString(), eq("id"))).thenReturn(file("new.mkv", "source")); return null; })
                .when(pat).rename(anyString(), anyString(), anyString());
        assertThatThrownBy(() -> organizer.resume(snapshot, actions, actions::put)).isInstanceOf(RuntimeException.class);
        assertThatThrownBy(() -> organizer.resume(snapshot, actions, actions::put)).isInstanceOf(RuntimeException.class);
        verify(pat, times(1)).rename(anyString(), anyString(), anyString());
        verify(pat, times(1)).move(anyString(), anyString(), anyString());
        when(pat.fileById(anyString(), eq("id"))).thenReturn(file("new.mkv", "target"));
        organizer.resume(snapshot, actions, actions::put);
        verify(pat, times(1)).move(anyString(), anyString(), anyString());
    }

    @Test void unfinishedSourceCannotBeCapturedAndUnfinishedTargetStillConflicts() {
        var unfinished = new PikPakPatClient.FileEntry("id", "old.mkv", "source", 42, false, "", false);
        when(pat.fileAtPath("/pikpak/Media/sub/old.mkv")).thenReturn(unfinished);
        assertThatThrownBy(() -> organizer.capture(plan)).isInstanceOf(RuntimeException.class);
        when(pat.fileAtPath("/pikpak/Media/sub/old.mkv")).thenReturn(file("old.mkv", "source"));
        when(pat.fileAtPath("/pikpak/Media/new.mkv")).thenReturn(unfinished);
        assertThatThrownBy(() -> organizer.capture(plan)).isInstanceOf(RuntimeException.class);
    }

    @Test void unavailableOrUnfinishedIdCannotVerifyAsCompletedTarget() {
        Snapshot snapshot = organizer.capture(plan);
        when(pat.fileById(anyString(), eq("id"))).thenReturn(null);
        assertThatThrownBy(() -> organizer.verifyFiles(snapshot)).isInstanceOf(RuntimeException.class);
        when(pat.fileById(anyString(), eq("id"))).thenReturn(new PikPakPatClient.FileEntry("id", "new.mkv", "target", 42, false, "", false));
        assertThatThrownBy(() -> organizer.verifyFiles(snapshot)).isInstanceOf(RuntimeException.class);
    }

    @Test void mappingChangeAndLegacySnapshotsNeverAuthorizePatWrites() {
        Snapshot snapshot = organizer.capture(plan);
        when(targets.matchesOrganizationNamespaceProof("registry")).thenReturn(false);
        assertThatThrownBy(() -> organizer.resume(snapshot, new HashMap<>(), (k,v) -> {})).isInstanceOf(RuntimeException.class);
        Snapshot legacy = new Snapshot(plan, "registry", snapshot.cloudPaths(), snapshot.files());
        assertThatThrownBy(() -> organizer.verifyFiles(legacy)).isInstanceOf(RuntimeException.class);
        verify(pat, never()).rename(anyString(), anyString(), anyString());
        verify(targets).matchesOrganizationNamespaceProof(snapshot.namespaceProof());
    }
}
