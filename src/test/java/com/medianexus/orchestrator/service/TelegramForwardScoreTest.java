package com.medianexus.orchestrator.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.medianexus.orchestrator.config.EmbyProperties;
import com.medianexus.orchestrator.dto.telegram.TelegramAutomationContract.ChannelRunResponse;
import com.medianexus.orchestrator.integration.emby.EmbyClient;
import com.medianexus.orchestrator.integration.emby.EmbyCollection;
import com.medianexus.orchestrator.integration.emby.EmbyItem;
import com.medianexus.orchestrator.integration.emby.EmbyItemState;
import com.medianexus.orchestrator.integration.emby.EmbyLibrary;
import com.medianexus.orchestrator.integration.emby.EmbyUserAccount;
import com.medianexus.orchestrator.mapper.TelegramForwardScoreMapper;
import com.medianexus.orchestrator.model.TelegramAutomationRun;
import com.medianexus.orchestrator.model.TelegramForwardScore;
import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class TelegramForwardScoreTest {
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void scoreUsesFixedRatioAnchors() {
        assertThat(TelegramForwardRanking.score(1.00)).isEqualTo(7.0);
        assertThat(TelegramForwardRanking.score(1.26)).isEqualTo(8.0);
        assertThat(TelegramForwardRanking.score(1.50)).isEqualTo(8.6);
        assertThat(TelegramForwardRanking.score(1.84)).isEqualTo(9.2);
        assertThat(TelegramForwardRanking.score(2.00)).isEqualTo(9.3);
        assertThat(TelegramForwardRanking.score(3.50)).isEqualTo(10.0);
        assertThat(TelegramForwardRanking.score(9.00)).isEqualTo(10.0);
    }

    @Test
    void badgesOnlyTheDayLeaderAtOrAboveTheThresholdAndIgnoresBackfill() throws Exception {
        List<TelegramForwardRanking.ScoredForward> scored = TelegramForwardRanking.scoreRun(List.of(
                channel(10, resource("leader", 0.050, 0.020, file(2, 20), file(9, 100))),
                channel(11, resource("raw-higher", 0.090, 0.040, file(3, 50))),
                backfill(12, resource("backfill", 0.200, 0.020, file(4, 80))),
                channel(13, resource("below", 0.010, 0.020, file(5, 80)))
        ), java.util.Map.of(
                "10:9", "/Media/Adult/Other/电报/作者/Main.MP4"
        ), LocalDate.of(2026, 11, 29));

        assertThat(scored).extracting(TelegramForwardRanking.ScoredForward::id)
                .containsExactly("10:leader", "11:raw-higher", "part:10:2");
        assertThat(scored.get(2).badge()).isFalse();
        assertThat(scored.get(2).score()).isEqualTo(scored.get(0).score());
        TelegramForwardRanking.ScoredForward leader = scored.get(0);
        assertThat(leader.badge()).isTrue();
        assertThat(leader.score()).isEqualTo(9.6);
        assertThat(leader.fileKey()).isEqualTo("10:9");
        assertThat(leader.folderName()).isEqualTo("作者");
        assertThat(leader.fileCount()).isEqualTo(2);
        assertThat(scored.get(1).badge()).isFalse();
        assertThat(TelegramForwardRanking.embyKey("/srv/media/STRM/Adult/Other/电报/作者/Ｍain.mp4"))
                .isEqualTo("作者/main");
    }

    @Test
    void doesNotBadgeADayWhoseLeaderIsBelowTheThreshold() throws Exception {
        List<TelegramForwardRanking.ScoredForward> scored = TelegramForwardRanking.scoreRun(List.of(
                channel(10, resource("close", 1.83, 1.0, file(1, 10)))
        ), java.util.Map.of(), LocalDate.of(2026, 11, 29));

        assertThat(scored).singleElement().satisfies(row -> {
            assertThat(row.badge()).isFalse();
            assertThat(row.score()).isEqualTo(9.2);
        });
    }

    @Test
    void badgeScalesToOneFifthOfThePosterAndStaysAtTheTopLeft() throws Exception {
        BufferedImage poster = new BufferedImage(500, 800, BufferedImage.TYPE_INT_RGB);
        java.awt.Graphics2D graphics = poster.createGraphics();
        graphics.setColor(Color.BLUE);
        graphics.fillRect(0, 0, 500, 800);
        graphics.dispose();
        ByteArrayOutputStream encoded = new ByteArrayOutputStream();
        ImageIO.write(poster, "png", encoded);

        BufferedImage badged = ImageIO.read(new java.io.ByteArrayInputStream(
                new TelegramForwardBadge().apply(encoded.toByteArray())));

        assertThat(badged.getWidth()).isEqualTo(500);
        assertThat(badged.getHeight()).isEqualTo(800);
        Color ribbon = new Color(badged.getRGB(92, 6));
        assertThat(ribbon.getRed()).isGreaterThan(180);
        assertThat(ribbon.getBlue()).isLessThan(30);
        assertThat(new Color(badged.getRGB(92, 170)).getBlue()).isGreaterThan(240);
        assertThat(new Color(badged.getRGB(490, 790)).getBlue()).isGreaterThan(240);
    }

    @Test
    void recordsEachResourceOnceAcrossManualAndBackfillRuns() throws Exception {
        TelegramForwardScoreMapper scores = mock(TelegramForwardScoreMapper.class);
        TelegramForwardScoreSync sync = sync(scores, mock(EmbyClient.class));
        TelegramAutomationRun run = scheduledRun();
        List<ChannelRunResponse> channels = List.of(
                channel(10, resource("once", 0.048, 0.026, file(2, 100)))
        );
        when(scores.selectById("10:once")).thenReturn(null);

        sync.recordRun(run, channels);
        when(scores.selectById("10:once")).thenReturn(new TelegramForwardScore());
        sync.recordRun(run, channels);

        ArgumentCaptor<TelegramForwardScore> inserted = ArgumentCaptor.forClass(TelegramForwardScore.class);
        verify(scores, times(1)).insert(inserted.capture());
        assertThat(inserted.getValue().getBadge()).isTrue();
        assertThat(inserted.getValue().getScore()).isEqualTo(9.2);
        assertThat(inserted.getValue().getFileKey()).isEqualTo("10:2");
        assertThat(inserted.getValue().getMainLibraryPath()).isEqualTo("/Media/Adult/Other/电报/作者/main.mp4");

        run.setTriggerType("MANUAL");
        sync.recordRun(run, channels);
        run.setTriggerType("SCHEDULED");
        run.setExecutionMode("BACKFILL");
        sync.recordRun(run, channels);
        verify(scores, times(1)).insert(org.mockito.ArgumentMatchers.any(TelegramForwardScore.class));
    }

    @Test
    void recheckWritesTheScoreAndBadgeOnceThenLeavesAReplacedPoster() throws Exception {
        TelegramForwardScoreMapper scores = mock(TelegramForwardScoreMapper.class);
        EmbyClient emby = mock(EmbyClient.class);
        TelegramForwardScoreSync sync = sync(scores, emby);
        TelegramForwardScore row = openRow(1, null);
        when(scores.selectList(any())).thenReturn(List.of(row));
        stubLibrary(emby, "movie", "/srv/media/STRM/Adult/Other/电报/loose.strm", null);
        byte[] original = solid(Color.BLUE);
        AtomicReference<byte[]> uploaded = new AtomicReference<>();
        when(emby.getPrimaryImage("movie")).thenAnswer(invocation -> uploaded.get() == null ? original : uploaded.get());
        doAnswer(invocation -> {
            uploaded.set(invocation.getArgument(1));
            return null;
        }).when(emby).uploadPrimaryImage(eq("movie"), any());

        sync.inspect(null);
        sync.inspect(null);

        verify(emby, times(2)).fillRating("movie", "admin", "/srv/media/STRM/Adult/Other/电报/loose.strm", 9.2);
        verify(emby, times(1)).uploadPrimaryImage(eq("movie"), any());
        assertThat(row.getBadgeWrittenAt()).isNotNull();
        assertThat(row.getOriginalSha()).isNotNull();
        assertThat(row.getBadgedSha()).isNotNull();
        assertThat(row.getPosterFrozen()).isFalse();

        row.setBadgeWrittenAt(null);
        row.setOriginalSha("original");
        row.setBadgedSha("badged");
        when(emby.getPrimaryImage("movie")).thenReturn(solid(Color.GREEN));
        sync.inspect(null);

        verify(emby, times(1)).uploadPrimaryImage(eq("movie"), any());
        assertThat(row.getBadgeWrittenAt()).isNotNull();
    }

    @Test
    void mainBadgeDoesNotWaitForCollection() throws Exception {
        TelegramForwardScoreMapper scores = mock(TelegramForwardScoreMapper.class);
        EmbyClient emby = mock(EmbyClient.class);
        TelegramForwardScoreSync sync = sync(scores, emby);
        TelegramForwardScore row = openRow(2, "作者");
        when(scores.selectList(any())).thenReturn(List.of(row));
        stubLibrary(emby, "movie", "/srv/media/STRM/Adult/Other/电报/作者/main.strm", null);
        byte[] original = solid(Color.BLUE);
        var images = new java.util.HashMap<String, byte[]>();
        when(emby.getPrimaryImage(any())).thenAnswer(i -> images.getOrDefault(i.getArgument(0), original));
        doAnswer(i -> { images.put(i.getArgument(0), i.getArgument(1)); return null; })
                .when(emby).uploadPrimaryImage(any(), any());

        sync.inspect(null);

        verify(emby).fillRating("movie", "admin", "/srv/media/STRM/Adult/Other/电报/作者/main.strm", 9.2);
        verify(emby).uploadPrimaryImage(eq("movie"), any());
        assertThat(row.getScoreWrittenAt()).isNull();
        assertThat(row.getBadgeWrittenAt()).isNull();

        when(emby.listCollectionVideoItems("box")).thenReturn(List.of(new EmbyItem("movie","m","Movie",null,null,null)));
        when(emby.listCollections("lib")).thenReturn(List.of(new EmbyCollection("box", "作者")));
        sync.inspect(null);

        verify(emby).fillRating("box", "admin", null, 9.2);
        verify(emby).uploadPrimaryImage(eq("movie"), any());
        verify(emby).uploadPrimaryImage(eq("box"), any());
        assertThat(row.getPosterFrozen()).isTrue();
        assertThat(row.getBoxsetBadgedSha()).isNotNull();
        assertThat(row.getScoreWrittenAt()).isNotNull();
        assertThat(row.getBadgeWrittenAt()).isNotNull();
        assertThat(row.getPosterFrozen()).isTrue();
    }

    @Test
    void sharedStemPointingToSmallMovNeverReceivesMainMp4Score() throws Exception {
        var scores = mock(TelegramForwardScoreMapper.class);
        var emby = mock(EmbyClient.class);
        var service = sync(scores, emby);
        String path = "/srv/media/STRM/Adult/Other/电报/loose.strm";
        stubLibrary(emby, "movie", path, null);
        when(scores.selectList(any())).thenReturn(List.of(openRow(1, null)));
        when(pointers.resolveOwnedMediaSourcePath(path)).thenReturn("/srv/media/CloudNAS/PikPak/Media/Adult/Other/电报/loose.mov");
        assertThat(service.inspect(null)).singleElement().satisfies(r -> assertThat(r.status()).isEqualTo("SYSTEM"));
        verify(emby, never()).fillRating(any(), any(), any(), org.mockito.ArgumentMatchers.anyDouble());
        verify(emby, never()).uploadPrimaryImage(any(), any());
    }

    private final LocalStrmDeletion pointers = mock(LocalStrmDeletion.class);

    @Test
    void backfillScoresButDoesNotCompete() {
        var rows = TelegramForwardRanking.scoreRun(List.of(backfill(10, resource("best", 3, 1, file(9,100)))),
                java.util.Map.of(), LocalDate.now(), false);
        assertThat(rows).singleElement().satisfies(r -> {
            assertThat(r.score()).isGreaterThan(9.0);
            assertThat(r.badge()).isFalse();
        });
    }

    private TelegramForwardScoreSync sync(TelegramForwardScoreMapper scores, EmbyClient emby) throws IOException {
        return new TelegramForwardScoreSync(scores, emby, new EmbyProperties(), new TelegramForwardBadge(), pointers, new com.medianexus.orchestrator.config.CloudDrive2Properties());
    }

    private void stubLibrary(EmbyClient emby, String movieId, String path, EmbyCollection collection) {
        when(emby.listLibraries()).thenReturn(List.of(new EmbyLibrary("lib", "Adult - Other", List.of())));
        when(emby.listUsers()).thenReturn(List.of(new EmbyUserAccount("admin", "admin", true, false)));
        when(pointers.resolveOwnedMediaSourcePath(path)).thenReturn(path.replace("/srv/media/STRM", "/srv/media/CloudNAS/PikPak/Media").replace(".strm", ".mp4"));
        var item = json.createObjectNode().put("Id", movieId).put("Path", path);
        item.putObject("ImageTags").put("Primary", "tag");
        when(emby.metadataInventory("lib", null)).thenReturn(List.of(item));
        when(emby.listCollections("lib")).thenReturn(collection == null ? List.of() : List.of(collection));
        when(emby.listItemStates(any())).thenAnswer(invocation -> {
            List<String> ids = invocation.getArgument(0);
            return ids.stream()
                    .map(id -> new EmbyItemState(id, id, "BoxSet", null, true, 1))
                    .toList();
        });
    }

    private TelegramForwardScore openRow(int fileCount, String folderName) {
        TelegramForwardScore row = new TelegramForwardScore();
        row.setId("10:once");
        row.setScore(9.2);
        row.setBadge(true);
        row.setFileCount(fileCount);
        row.setFolderName(folderName);
        row.setMainLibraryPath(folderName == null
                ? "/Media/Adult/Other/电报/loose.mp4"
                : "/Media/Adult/Other/电报/作者/main.mp4");
        row.setPosterFrozen(false);
        return row;
    }

    private TelegramAutomationRun scheduledRun() throws Exception {
        TelegramAutomationRun run = new TelegramAutomationRun();
        run.setTriggerType("SCHEDULED");
        run.setExecutionMode("FOLLOW");
        run.setStartedAt(LocalDateTime.of(2026, 11, 29, 0, 5));
        run.setMediaDelivery(json.readTree("""
                {"files":[{"key":"10:2","libraryPath":"/Media/Adult/Other/电报/作者/main.mp4"}]}
                """));
        return run;
    }

    private ChannelRunResponse channel(long sourceId, ObjectNode resource) {
        ObjectNode worker = json.createObjectNode();
        worker.putArray("selectedResources").add(resource);
        return new ChannelRunResponse(
                "channel", sourceId, "频道", "SUCCEEDED", 1, 1, 0, 1, 1, null, worker, null
        );
    }

    private ChannelRunResponse backfill(long sourceId, ObjectNode resource) {
        ChannelRunResponse response = channel(sourceId, resource);
        ((ObjectNode) response.workerResponse()).put("nextBackfillBeforeMessageId", 1);
        return response;
    }

    private ObjectNode resource(String id, double rate, double threshold, ObjectNode... files) {
        ObjectNode resource = json.createObjectNode();
        resource.put("status", "FORWARDED");
        resource.put("resourceId", id);
        resource.put("forwardRate", rate);
        resource.put("threshold", threshold);
        var mediaFiles = resource.putArray("mediaFiles");
        for (ObjectNode file : files) {
            mediaFiles.add(file);
        }
        return resource;
    }

    private ObjectNode file(long messageId, long size) {
        ObjectNode file = json.createObjectNode();
        file.put("messageId", messageId);
        file.put("size", size);
        return file;
    }

    private byte[] solid(Color color) throws IOException {
        BufferedImage image = new BufferedImage(500, 800, BufferedImage.TYPE_INT_RGB);
        java.awt.Graphics2D graphics = image.createGraphics();
        graphics.setColor(color);
        graphics.fillRect(0, 0, 500, 800);
        graphics.dispose();
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        ImageIO.write(image, "png", output);
        return output.toByteArray();
    }
}
