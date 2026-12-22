package com.medianexus.orchestrator.service;

import com.medianexus.orchestrator.config.CloudDrive2Properties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.util.List;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ForumSizeIndexTest {
    @Test void sharesScanAndNeverPublishesPartialResults(@TempDir Path dir) throws Exception {
        var cloud = new CloudDrive2Properties();
        cloud.setMediaSourcePathPrefix(dir.toString());
        var file = Files.createDirectories(dir.resolve("Media/Adult/JAV")).resolve("test.mp4");
        Files.write(file, new byte[12]);
        var pointers = mock(LocalStrmDeletion.class);
        when(pointers.strmFiles(any())).thenReturn(List.of("first","second"));
        var release = new CountDownLatch(1);
        var started = new CountDownLatch(1);
        when(pointers.resolveMediaSourcePath("first")).thenReturn(file.toString());
        when(pointers.resolveMediaSourcePath("second")).thenAnswer(call -> {
            started.countDown();
            if (!release.await(5,TimeUnit.SECONDS)) throw new IllegalStateException();
            return dir.resolve("Media/Adult/missing").toString();
        });
        var index = new ForumSizeIndex(pointers,cloud);
        try {
            assertTrue(index.snapshot().isEmpty());
            assertTrue(started.await(3,TimeUnit.SECONDS));
            assertTrue(index.snapshot().isEmpty());
            release.countDown();
            for(int i=0; i<150 && index.snapshot().isEmpty(); i++) Thread.sleep(10);
            assertEquals(List.of("/pikpak/Media/Adult/JAV/test.mp4"),index.snapshot().orElseThrow().get(12L));
            verify(pointers,times(1)).strmFiles(any());
        } finally { release.countDown();index.stop(); }
    }

    @Test void doesNotAcceptAnUnavailableLibrary() throws Exception {
        var pointers = mock(LocalStrmDeletion.class);
        when(pointers.strmFiles(any())).thenReturn(List.of());
        var index = new ForumSizeIndex(pointers,new CloudDrive2Properties());
        try {
            assertThrows(CompletionException.class,()->{
                for(int i=0;i<150;i++){
                    assertTrue(index.snapshot().isEmpty());
                    Thread.sleep(10);
                }
            });
        } finally {index.stop();}
    }
    @Test void retriesOneFailedScanBeforePublishing(@TempDir Path dir) throws Exception {
        var cloud = new CloudDrive2Properties();
        cloud.setMediaSourcePathPrefix(dir.toString());
        var file = Files.createDirectories(dir.resolve("Media/Adult/JAV")).resolve("test.mp4");
        Files.write(file, new byte[12]);
        var pointers = mock(LocalStrmDeletion.class);
        when(pointers.strmFiles(any())).thenThrow(new IllegalStateException()).thenReturn(List.of("entry"));
        when(pointers.resolveMediaSourcePath("entry")).thenReturn(file.toString());
        var index = new ForumSizeIndex(pointers,cloud);
        try {
            for (int i=0;i<150 && index.snapshot().isEmpty();i++) Thread.sleep(10);
            assertEquals(1,index.snapshot().orElseThrow().size());
            verify(pointers,times(2)).strmFiles(any());
        } finally {index.stop();}
    }

    @Test void usesEmbyIndexedSizeWithoutTouchingMissingMountAndRecordsIncrementally(@TempDir Path dir) throws Exception {
        var cloud = new CloudDrive2Properties();
        cloud.setMediaSourcePathPrefix(dir.toString());
        cloud.setStrmPathPrefix(dir.resolve("STRM").toString());
        var pointers = mock(LocalStrmDeletion.class);
        var emby = mock(com.medianexus.orchestrator.integration.emby.EmbyClient.class);
        String strmFile = dir.resolve("STRM/Adult/JAV/hit.strm").toString();
        String missingSource = dir.resolve("Media/Adult/JAV/hit.mp4").toString();
        when(emby.listMediaSizesUnderRoot(anyString())).thenReturn(java.util.Map.of(strmFile, 4096L));
        when(pointers.strmFiles(any())).thenReturn(List.of(strmFile));
        when(pointers.resolveMediaSourcePath(strmFile)).thenReturn(missingSource);
        var index = new ForumSizeIndex(pointers, cloud, emby);
        try {
            for (int i = 0; i < 150 && index.snapshot().isEmpty(); i++) Thread.sleep(10);
            assertEquals(List.of("/pikpak/Media/Adult/JAV/hit.mp4"), index.snapshot().orElseThrow().get(4096L));
            index.record(8192L, "/pikpak/Media/Adult/Other/色花堂/2026-12-22/new.mp4");
            assertEquals(List.of("/pikpak/Media/Adult/Other/色花堂/2026-12-22/new.mp4"), index.snapshot().orElseThrow().get(8192L));
        } finally { index.stop(); }
    }
}
