package com.medianexus.orchestrator.dto.subtitle;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;

@Schema(description = "确认选择的字幕；至少一项且 ID 不重复；批次 overwrite 必须为 false")
public record SubtitleCommitRequest(List<Selection> files, boolean overwrite) {
    @Schema(description = "预览文件 ID；可修改语言或视频；逐文件 overwrite 默认 false，只能替换该预览中确切的同名冲突字幕")
    public record Selection(String id, String language, @JsonProperty("video_name") String videoName,
                            @Schema(description = "明确替换本文件；目标改变时须重新预览") boolean overwrite) {
        public Selection(String id, String language, String videoName) {
            this(id, language, videoName, false);
        }
    }
}
