package com.medianexus.orchestrator.service;

import com.medianexus.orchestrator.config.CloudDrive2Properties;
import com.medianexus.orchestrator.integration.emby.EmbyClient;
import com.medianexus.orchestrator.integration.emby.EmbyItemState;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.mockito.Mockito.*;

class AdultArtworkQueueTest {
    @Test void recheckBeforeReplacingMissingImages(){
        var emby = mock(EmbyClient.class);
        var queue = new AdultArtworkQueue(null,emby,null,null,new CloudDrive2Properties());
        var retry = new AdultArtworkQueue.Entry("1",4,1);
        String path = "/srv/media/STRM/Adult/Sehuatang/movie.strm";
        when(emby.listItemStates(List.of("1")))
            .thenReturn(List.of(new EmbyItemState("1","test","Movie",path,true,0)))
            .thenReturn(List.of(new EmbyItemState("1","test","Movie","/other/movie.strm",false,0)))
            .thenReturn(List.of(new EmbyItemState("1","test","Movie",path,false,0)));
        queue.refreshMissing(retry);
        queue.refreshMissing(retry);
        verify(emby,never()).refreshItemImages(any());
        queue.refreshMissing(retry);
        verify(emby).refreshItemImages("1");
        queue.stop();
    }
}
