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
}
