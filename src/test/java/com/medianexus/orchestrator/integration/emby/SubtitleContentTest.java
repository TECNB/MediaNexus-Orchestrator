package com.medianexus.orchestrator.integration.emby;

import static org.assertj.core.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SubtitleContentTest {
    private static final String SRT = "1\r\n00:00:01,000 --> 00:00:02,000\r\n新字幕\r\n\r\n";

    @Test void utf16AndUtf8SrtPreserveCueTextAndTimelineDespiteRenumbering() {
        var expected = SubtitleContent.fromBytes("Video.srt", SRT.getBytes(StandardCharsets.UTF_16));
        assertThat(expected.matches("7\n00:00:01,000 --> 00:00:02,000\n新字幕\n".getBytes(StandardCharsets.UTF_8))).isTrue();
        assertThat(expected.matches(SRT.replace("新字幕", "旧字幕").getBytes(StandardCharsets.UTF_8))).isFalse();
        assertThat(expected.matches(SRT.replace("00:00:01,000", "00:00:01,001").getBytes(StandardCharsets.UTF_8))).isFalse();
        assertThat(expected.matches((SRT + "2\r\n00:00:03,000 --> 00:00:04,000\r\nextra\r\n").getBytes(StandardCharsets.UTF_8))).isFalse();
    }
    @Test void bomlessUtf16SrtMatchesUtf8WithoutDroppingTextOrTiming() {
        for (var charset : new java.nio.charset.Charset[] {StandardCharsets.UTF_16LE, StandardCharsets.UTF_16BE}) {
            var expected = SubtitleContent.fromBytes("Video.srt", SRT.getBytes(charset));
            assertThat(expected.matches(SRT.replace("\r\n", "\n").getBytes(StandardCharsets.UTF_8))).isTrue();
            assertThat(expected.matches(SRT.replace("新字幕", "旧字幕").getBytes(StandardCharsets.UTF_8))).isFalse();
        }
    }


    @Test void otherTextFormatsCompareAllFieldsAndOnlyNormalizeEncodingAndNewlines() {
        for (String extension : new String[] {"ass", "ssa", "vtt"}) {
            var expected = SubtitleContent.fromBytes("Video." + extension, "[Script Info]\r\n文本\r\n".getBytes(StandardCharsets.UTF_16));
            assertThat(expected.matches("[Script Info]\n文本\n".getBytes(StandardCharsets.UTF_8))).isTrue();
            assertThat(expected.matches("[Script Info]\n别的\n".getBytes(StandardCharsets.UTF_8))).isFalse();
        }
    }

    @Test void binarySupRequiresIdenticalBytes() {
        var expected = SubtitleContent.fromBytes("Video.sup", new byte[] {80, 71, 0, 1, 2});
        assertThat(expected.matches(new byte[] {80, 71, 0, 1, 2})).isTrue();
        assertThat(expected.matches(new byte[] {80, 71, 0, 1, 3})).isFalse();
    }

    @Test void unknownConversionRemainsUnconfirmedRatherThanAcceptingAnyText() {
        var expected = SubtitleContent.fromBytes("Video.srt", new byte[] {(byte) 0xff, 1, 2});
        assertThat(expected.matches(new byte[] {(byte) 0xff, 1, 2})).isTrue();
        assertThatThrownBy(() -> expected.matches(SRT.getBytes(StandardCharsets.UTF_8)))
                .hasMessageContaining("转换").hasMessageContaining("待确认");
    }

    @Test void rejectsEmptyAndOversizedContentAndBoundedFileReads(@TempDir Path temp) throws Exception {
        assertThatThrownBy(() -> SubtitleContent.fromBytes("Video.srt", new byte[0])).hasMessageContaining("空");
        Path file = temp.resolve("Video.sup");
        try (var channel = java.nio.channels.FileChannel.open(file, java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.WRITE)) {
            channel.position(SubtitleContent.MAX_BYTES); channel.write(java.nio.ByteBuffer.wrap(new byte[] {1}));
        }
        assertThatThrownBy(() -> SubtitleContent.read(file)).hasMessageContaining("64 MiB");
        Path link = temp.resolve("link.sup"); Files.createSymbolicLink(link, file);
        assertThatThrownBy(() -> SubtitleContent.read(link)).isInstanceOf(java.io.IOException.class);
    }
}
