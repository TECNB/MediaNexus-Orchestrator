package com.medianexus.orchestrator.service;

import com.medianexus.orchestrator.integration.emby.EmbyClient;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/** The existing MOV retains its Emby identity. Only create a second, extension-qualified pointer. */
final class TelegramPlaybackSplit {
    static String original(String path) {
        return path.endsWith(".mp4.strm") ? path.substring(0, path.length() - 9) + ".strm" : path;
    }

    record Pending(String status, String reason) {}

    static Pending separate(String path, String pointer, String saved, LocalStrmDeletion pointers,
                           EmbyClient emby, String library) throws IOException {
        String main = pointer.substring(0, pointer.length() - 4) + ".mp4";
        if (!pointer.endsWith(".mov") || !saved.contains("/Adult/Other/电报/")
                || !main.endsWith(saved.substring(saved.indexOf("/Adult/Other/电报/"))))
            return new Pending("SYSTEM", "评分登记的文件与当前播放文件不同，未写入评分");
        Path sibling = Path.of(path.substring(0, path.length() - 5) + ".mp4.strm");
        String output = sibling.toString();
        if (!Files.isRegularFile(Path.of(pointer), LinkOption.NOFOLLOW_LINKS)
                || !Files.isRegularFile(Path.of(main), LinkOption.NOFOLLOW_LINKS)
                || Files.size(Path.of(main)) <= 0 || Files.size(Path.of(pointer)) <= 0
                || !pointer.equals(pointers.resolveOwnedMediaSourcePath(path)))
            return new Pending("SYSTEM", "同名视频的源文件尚未全部核实，已保留原播放入口");
        var existing = emby.findLibraryVideoItemsByPath(library, output);
        if (Files.notExists(sibling, LinkOption.NOFOLLOW_LINKS) && existing.isEmpty()) {
            Files.writeString(sibling, main, StandardOpenOption.CREATE_NEW);
        }
        if (!main.equals(pointers.resolveOwnedMediaSourcePath(output)) || existing.size() > 1)
            return new Pending("SYSTEM", "同名视频的独立入口已被占用，未覆盖原文件");
        if (existing.isEmpty()) {
            emby.notifyMediaCreated(java.util.List.of(output));
            return new Pending("WAIT", "已为 MP4 单独建立入口，等待媒体库收录。MOV 播放记录保留");
        }
        return output.equals(existing.get(0).path()) ? null : new Pending("SYSTEM", "新入口与收录位置不符，请核对文件");
    }
}
