package com.medianexus.orchestrator.integration.clouddrive;

import com.medianexus.orchestrator.config.CloudDrive2Properties;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.*;

class ForumMoverTest {
    @Test void refreshOnlyThePublishedForumDirectory(){
        var files = mock(CloudDrive2FileOperations.class);
        var mover = new ForumMover(files,new CloudDrive2Properties());
        String dir = "/Media/Adult/Other/色花堂/2026-12-18";
        mover.refreshDirectory(dir);
        verify(files).list("/WebDAV"+dir,true);
        assertThrows(IllegalArgumentException.class,()->mover.refreshDirectory(dir+"/../../电报"));
        assertThrows(IllegalArgumentException.class,()->mover.refreshDirectory("/Media/Adult/Other/色花堂"));
        verifyNoMoreInteractions(files);
    }

    @Test void advanceUsesCachedListingsBeforeForceRefreshing() {
        var files = mock(CloudDrive2FileOperations.class);
        var mover = new ForumMover(files, new CloudDrive2Properties());
        when(files.list("/WebDAV/Media/Adult/Other/色花堂", false))
                .thenReturn(java.util.List.of(new CloudDrive2FileEntry("2026-12-20", "/WebDAV/Media/Adult/Other/色花堂/2026-12-20", 0, true)));
        when(files.list("/WebDAV/Media/Adult/Other/色花堂/2026-12-20", false)).thenReturn(java.util.List.of());
        when(files.list("/WebDAV/MediaNexus-Forum95/42/sub", false))
                .thenReturn(java.util.List.of(new CloudDrive2FileEntry("clip.mp4", "/WebDAV/MediaNexus-Forum95/42/sub/clip.mp4", 123L, false)));
        mover.advance("/MediaNexus-Forum95/42/sub/clip.mp4", "/Media/Adult/Other/色花堂/2026-12-20/clip.mp4", 123L);
        verify(files, never()).list(anyString(), eq(true));
        verify(files).move(java.util.List.of("/WebDAV/MediaNexus-Forum95/42/sub/clip.mp4"), "/WebDAV/Media/Adult/Other/色花堂/2026-12-20");
    }
}
