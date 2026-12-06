package com.medianexus.orchestrator.integration.emby;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/** Bounded fingerprints of verified output; SRT equivalence retains every cue's text and timing. */
public final class SubtitleContent {
    public static final int MAX_BYTES = 64 * 1024 * 1024;
    private static final Pattern TIMING = Pattern.compile(
            "(\\d{2,}):([0-5]\\d):([0-5]\\d)[,.](\\d{3})[ \\t]+-->[ \\t]+(\\d{2,}):([0-5]\\d):([0-5]\\d)[,.](\\d{3})");
    private final String extension;
    private final String rawSha256;
    private final String normalizedSha256;

    private SubtitleContent(String extension, byte[] bytes) {
        this.extension = extension;
        this.rawSha256 = sha256(bytes);
        String normalized = normalize(extension, bytes);
        this.normalizedSha256 = normalized == null ? null : sha256(normalized.getBytes(StandardCharsets.UTF_8));
    }

    public static SubtitleContent fromBytes(String name, byte[] bytes) {
        if (bytes.length == 0) throw new IllegalStateException("字幕内容为空，待确认");
        if (bytes.length > MAX_BYTES) throw new IllegalStateException("字幕超过 64 MiB 内容核验上限，待确认");
        return new SubtitleContent(name.substring(name.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT), bytes);
    }

    /** Reject a final symlink and cap actual bytes, including files that grow after the size check. */
    public static byte[] read(Path path) throws IOException {
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) throw new IOException("字幕不是可读普通文件");
        if (Files.size(path) > MAX_BYTES) throw new IllegalStateException("字幕超过 64 MiB 内容核验上限，待确认");
        try (var input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) { return readBounded(input); }
    }

    static byte[] readBounded(InputStream input) throws IOException {
        byte[] bytes = input.readNBytes(MAX_BYTES + 1);
        if (bytes.length > MAX_BYTES) throw new IllegalStateException("字幕超过 64 MiB 内容核验上限，待确认");
        return bytes;
    }

    public String rawSha256() { return rawSha256; }

    public boolean matches(byte[] observed) {
        if (observed.length == 0) return false;
        if (observed.length > MAX_BYTES) throw new IllegalStateException("字幕超过 64 MiB 内容核验上限，待确认");
        if (rawSha256.equals(sha256(observed))) return true;
        if ("sup".equals(extension)) return false;
        String normalized = normalize(extension, observed);
        if (normalizedSha256 == null || normalized == null)
            throw new IllegalStateException("字幕转换或编码无法确认，保留待确认；不会以非空内容判成功");
        return normalizedSha256.equals(sha256(normalized.getBytes(StandardCharsets.UTF_8)));
    }

    private static String normalize(String extension, byte[] bytes) {
        if (!Set.of("srt", "ass", "ssa", "vtt").contains(extension)) return null;
        try {
            var charset = StandardCharsets.UTF_8;
            int offset = 0;
            if (bytes.length >= 2 && bytes[0] == (byte) 0xff && bytes[1] == (byte) 0xfe) {
                charset = StandardCharsets.UTF_16LE; offset = 2;
            } else if (bytes.length >= 2 && bytes[0] == (byte) 0xfe && bytes[1] == (byte) 0xff) {
                charset = StandardCharsets.UTF_16BE; offset = 2;
            } else if (bytes.length >= 4 && bytes[0] != 0 && bytes[1] == 0 && bytes[2] != 0 && bytes[3] == 0) {
                charset = StandardCharsets.UTF_16LE;
            } else if (bytes.length >= 4 && bytes[0] == 0 && bytes[1] != 0 && bytes[2] == 0 && bytes[3] != 0) {
                charset = StandardCharsets.UTF_16BE;
            } else if (bytes.length >= 3 && bytes[0] == (byte) 0xef && bytes[1] == (byte) 0xbb && bytes[2] == (byte) 0xbf) {
                offset = 3;
            }
            String text = charset.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes, offset, bytes.length - offset))
                    .toString().replace("\r\n", "\n").replace('\r', '\n');
            if (text.indexOf('\0') >= 0) return null;
            return "srt".equals(extension) ? srtCues(text) : text;
        } catch (CharacterCodingException invalid) { return null; }
    }

    private static String srtCues(String text) {
        String[] lines = text.split("\n", -1);
        var canonical = new StringBuilder();
        int i = 0, cues = 0;
        while (i < lines.length) {
            while (i < lines.length && lines[i].isEmpty()) i++;
            if (i == lines.length) break;
            if (lines[i].matches("[0-9]+")) i++;
            if (i == lines.length) return null;
            var timing = TIMING.matcher(lines[i++]);
            if (!timing.matches()) return null;
            StringBuilder cue = new StringBuilder();
            for (int group = 1; group <= 8; group++) cue.append(timing.group(group)).append('|');
            int body = i;
            while (i < lines.length && !lines[i].isEmpty()) cue.append('\n').append(lines[i++]);
            if (i == body) return null;
            canonical.append(cue.length()).append(':').append(cue);
            cues++;
        }
        return cues == 0 ? null : canonical.toString();
    }

    private static String sha256(byte[] bytes) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
}
