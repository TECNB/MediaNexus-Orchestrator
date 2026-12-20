package com.medianexus.orchestrator.dto.subtitle;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;

public final class LocalSubtitles {
    private LocalSubtitles() {}

    @Schema(description = "可见的电影、电视剧和动漫")
    public record Page(List<Work> items, int total, boolean canEdit) {}
    @Schema(description = "媒体库作品，library 为 movies、tv 或 anime")
    public record Work(String id, String library, String title, String original, String year, String poster,
                       @Schema(description = "同名同年作品的库目录标记，唯一作品为空串") String source,
                       @com.fasterxml.jackson.annotation.JsonIgnore Integer tmdbId) {
        public Work(String id, String library, String title, String original, String year, String poster, String source) {
            this(id, library, title, original, year, poster, source, null);
        }
    }
    @Schema(description = "电影版本或剧集视频，剧集按季分组；电影季集为 0")
    public record Video(String id, String name, int season, int episode, List<Sidecar> files,
                        List<String> internal, List<String> other, List<Event> history) {}
    @Schema(description = "外挂文件；id 绑定原路径和文件版本，只有真实读回一致时 readable 才为真")
    public record Sidecar(String id, String language, String format, long size, String path,
                          boolean readable, List<Event> events) {}
    @Schema(description = "实际发生的操作及时间")
    public record Event(String time, String text) {}
    @Schema(description = "本地预览结果，30 分钟内单次有效")
    public record Preview(String id, List<Candidate> files, List<String> skipped) {}
    @Schema(description = "匹配到的字幕；reason 非空不可直接新增，replaceIds 为可明确替换的原文件版本")
    public record Candidate(int index, String original, String video, String target, String reason,
                            String language, List<String> replaceIds, boolean autoReplace,
                            @Schema(description = "本次预览内同一落盘原件共用的编号，未匹配为 -1") int originalIndex) {}
    @Schema(description = "确认预览中勾选的条目")
    public record Selection(String id, List<Integer> indexes,
            @Schema(description = "可选，每个替换项必须明确指定原文件版本") List<Replacement> replacements) {
        public Selection(String id, List<Integer> indexes) { this(id, indexes, List.of()); }
    }
    @Schema(description = "预览行号与同视频同语言的原文件版本")
    public record Replacement(int index, String file) {}
    @Schema(description = "当前电影版本或整季中明确勾选的外挂文件版本")
    public record Removal(List<String> files) {}
    @Schema(description = "写入结果，失败按文件返回")
    public record Outcome(int completed, List<String> warnings) {}
}
