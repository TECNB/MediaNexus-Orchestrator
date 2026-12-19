package com.medianexus.orchestrator.service;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.medianexus.orchestrator.config.CloudDrive2Properties;
import com.medianexus.orchestrator.integration.emby.*;
import com.medianexus.orchestrator.mapper.SehuatangScoreMapper;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SehuatangMetadataTest {
    @Test void refusesCrossLibraryAndRepointedAlias(@TempDir Path tmp) throws Exception {
        Path root = tmp.toRealPath();
        Path real = Files.createDirectories(root.resolve("Adult/Other/色花堂"));
        Path tg = Files.createDirectories(root.resolve("Adult/Other/电报"));
        Path alias = Files.createSymbolicLink(root.resolve("Adult/Sehuatang"), real);
        var props = new CloudDrive2Properties();
        props.setStrmPathPrefix(root.toString());
        var pointers = new LocalStrmDeletion(props);
        var file = Files.writeString(real.resolve("a.strm"), "/sample.mp4");
        var visible = pointers.embyPath(file.toString());
        assertThat(pointers.resolveMediaSourcePath(visible)).isEqualTo("/sample.mp4");
        assertThat(AdminMediaLibraryScope.ADULT_OTHER.ownsPath(visible)).isFalse();
        assertThat(AdminMediaLibraryScope.ADULT_SEHUATANG.ownsPath(tg.resolve("a.mp4").toString())).isFalse();
        Files.delete(alias);
        Files.createSymbolicLink(alias, tg);
        assertThatThrownBy(() -> pointers.delete(List.of(visible))).isInstanceOf(IllegalStateException.class);
        assertThat(file).exists();
    }

    @Test void replacesOnlyGeneratedTitles() {
        String path = "/Adult/Sehuatang/2026-11-29/sample - SHT123.strm";
        for (String name : List.of("11-29", "2026-11-29", "sample - SHT123", ""))
            assertThat(SehuatangMetadata.generatedTitle(name, path)).isTrue();
        assertThat(SehuatangMetadata.generatedTitle("人工片名 11-29", path)).isFalse();
    }

    @Test void readsBackFeaturedPosterAndPreservesManualReplacement() throws Exception {
        verifyPoster(true, false, "热门精选");
    }

    @Test void dailyUsesTelegramRibbonAndMonthlyTakesPriority() throws Exception {
        verifyPoster(false, true, "当日最佳");
        verifyPoster(true, true, "热门精选");
    }

    private void verifyPoster(boolean featured, boolean daily, String expected) throws Exception {
        var emby = mock(EmbyClient.class);
        var pointers = mock(LocalStrmDeletion.class);
        var scores = mock(SehuatangScoreMapper.class);
        var props = new CloudDrive2Properties();
        var service = new SehuatangMetadata(emby, pointers, scores, new TelegramForwardBadge(), props, mock(SehuatangCollections.class));
        String root = props.getStrmPathPrefix()+"/Adult/Sehuatang";
        String path = root+"/2026-12-01/a.strm";
        String source = props.getMediaSourcePathPrefix()+"/Media/Adult/Other/色花堂/2026-12-01/a.mp4";
        when(emby.hasPrimaryImage("1")).thenReturn(true);
        when(emby.listLibraries()).thenReturn(List.of(new EmbyLibrary("lib","Adult-Sehuatang",List.of(root))));
        when(emby.listUsers()).thenReturn(List.of(new EmbyUserAccount("user","",true,false)));
        var movie = new ObjectMapper().createObjectNode().put("Id","1").put("Name","12-01").put("Path",path).put("CommunityRating",9.9);
        movie.putObject("ImageTags").put("Primary","yes");
        when(emby.metadataInventory("lib", Set.of("1"))).thenReturn(List.of(movie));
        when(pointers.resolveOwnedMediaSourcePath(path)).thenReturn(source);
        when(pointers.resolveMediaSourcePath(path)).thenReturn(source);
        var row = new AtomicReference<>(new SehuatangScoreMapper.Score(1,source,9.9,featured,daily,null,null));
        String title = "【原帖】示例标题【1V/1.2G】";
        when(scores.postTitle(1)).thenReturn(title);
        doAnswer(i -> { movie.put("Name", title); return null; }).when(emby).fillPostTitle("1","user",path,"12-01",title);
        when(scores.find(source)).thenAnswer(i -> row.get());
        when(scores.claim(eq(1L),eq(source),anyString(),anyString())).thenAnswer(i -> {
            row.set(new SehuatangScoreMapper.Score(1,source,9.9,featured,daily,i.getArgument(2),i.getArgument(3)));
            return 1;
        });
        var image = new java.io.ByteArrayOutputStream();
        javax.imageio.ImageIO.write(new java.awt.image.BufferedImage(300,450,1),"png",image);
        var poster = new AtomicReference<>(image.toByteArray());
        when(emby.getPrimaryImage("1")).thenAnswer(i -> poster.get());
        doAnswer(i -> {poster.set(i.getArgument(1));return null;}).when(emby).uploadPrimaryImage(eq("1"),any());
        for(int i=0;i<2;i++) assertThat(service.inspect(Set.of("1"), (a,b)->{}).get(0).after().badge()).isEqualTo(expected);
        var ribbons = new TelegramForwardBadge();
        assertThat(poster.get()).isEqualTo(featured ? ribbons.featured(image.toByteArray()) : ribbons.apply(image.toByteArray()));
        poster.set(new byte[]{1,2,3});
        assertThat(service.inspect(Set.of("1"), (a,b)->{}).get(0).after().badge()).isEqualTo("自选封面");
        verify(emby).fillPostTitle("1","user",path,"12-01",title);
        verify(emby).uploadPrimaryImage(eq("1"),any());
    }
}
