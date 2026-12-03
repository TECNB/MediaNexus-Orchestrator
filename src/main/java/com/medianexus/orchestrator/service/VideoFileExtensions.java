package com.medianexus.orchestrator.service;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;

/** 已验证发行标记只影响视频识别，不改变云端文件名或放行任意复合后缀。 */
public final class VideoFileExtensions {
    private static final List<String> SUPPORTED = List.of(
            "mp4", "mkv", "avi", "mov", "wmv", "flv", "m2ts", "ts", "webm", "rmvb");

    private VideoFileExtensions() { }

    public static boolean isVideo(String name) {
        int dot = name == null ? -1 : name.lastIndexOf('.');
        if (dot < 0) return false;
        String suffix = name.substring(dot + 1).toLowerCase(Locale.ROOT);
        if (suffix.endsWith(" ltx")) suffix = suffix.substring(0, suffix.length() - 4);
        return SUPPORTED.contains(suffix);
    }

    /** SmartStrm 接受逗号分隔扩展名；内部空格必须保留，禁用哨兵保持不变。 */
    public static String includeLtxSuffixes(String extensions) {
        var result = new LinkedHashSet<>(List.of(extensions.split(",")));
        for (String extension : List.copyOf(result)) {
            if (SUPPORTED.contains(extension.toLowerCase(Locale.ROOT))) result.add(extension + " ltx");
        }
        return String.join(",", result);
    }
}
