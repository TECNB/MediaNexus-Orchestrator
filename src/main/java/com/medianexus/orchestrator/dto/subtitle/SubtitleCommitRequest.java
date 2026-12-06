package com.medianexus.orchestrator.dto.subtitle;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;

@Schema(description = "确认选择的字幕；至少一项且 ID 不重复；批次 overwrite 必须为 false")
public record SubtitleCommitRequest(List<Selection> files, boolean overwrite) {
    @Schema(description = "预览文件 ID；逐文件明确替换；修改语言或视频须重新预览")
    public record Selection(String id, String language, @JsonProperty("video_name") String videoName,
                            @Schema(description = "明确替换本文件；目标改变时须重新预览") boolean overwrite,
                            @JsonProperty("replace_name") @Schema(description = "预览中的旧字幕候选文件名；省略时仅兼容同名替换", nullable = true, requiredMode = Schema.RequiredMode.NOT_REQUIRED) String replaceName) {
        public Selection(String id, String language, String videoName, boolean overwrite) {
            this(id, language, videoName, overwrite, null);
        }
        public Selection(String id, String language, String videoName) {
            this(id, language, videoName, false, null);
        }
    }
}
