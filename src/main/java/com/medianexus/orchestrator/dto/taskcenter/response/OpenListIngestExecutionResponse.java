package com.medianexus.orchestrator.dto.taskcenter.response;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;
import java.util.Map;

@Schema(description = "本次入库的整理计划、操作权限和逐文件交付证据")
public record OpenListIngestExecutionResponse(
        @Schema(description = "对应作品的竖版封面，未取得时为 null", nullable = true)
        @JsonProperty("poster_url") String posterUrl,
        @Schema(description = "目标季，无季度记录时为 null", nullable = true) Integer season,
        @Schema(description = "脱敏下载标识，缺少有效标识时为 null", nullable = true)
        @JsonProperty("magnet_hint") String magnetHint,
        @Schema(description = "计划目标目录，历史任务未记录时为 null", nullable = true)
        @JsonProperty("target_directory") String targetDirectory,
        @Schema(description = "IDENTITY_CONFIRM、REPLACE_CONFIRM、MISSING_CONFIRM、REVIEW、STOPPED、ORGANIZING、MOUNT、STRM、EMBY、COMPLETE 或 REJECTED，暂无阶段证据时为 null", nullable = true)
        String phase,
        @Schema(description = "当前阶段说明，无说明时为 null", nullable = true) String message,
        @Schema(description = "当前用户可执行的 CONFIRM_IDENTITY、CONFIRM_REPLACE、CONFIRM_MISSING、REJECT、RECHECK、REVERIFY（保留双源复验）或 RESUME")
        List<String> actions,
        @Schema(description = "执行版本，未记录版本也无可用操作时为 null", nullable = true) Long revision,
        @Schema(description = "替换后将失去的旧集号") @JsonProperty("missing_episodes") List<Integer> missingEpisodes,
        @Schema(description = "原版本的播放指针数，没有旧版快照时为 null", nullable = true)
        @JsonProperty("previous_video_count") Integer previousVideoCount,
        List<Check> checks,
        List<File> files,
        @Schema(description = "已记录的 T0 至 T8 时间点，Unix 毫秒，未观测的时间点省略") Map<String, Long> milestones,
        @Schema(description = "本次尝试按登记顺序排列的整理批次，历史未采集时为空") List<Batch> batches,
        @Schema(description = "最近扫描尝试 scan、核验 mount、strm、emby，通知受理 notified，预查通过 existing、indexed 的 Unix 毫秒时间，未记录则省略")
        Map<String, Long> observations,
        @Schema(description = "最近的交付核查代码，没有记录时为 null", nullable = true)
        @JsonProperty("delivery_error") String deliveryError,
        @Schema(description = "当前 CD2 清单核验进度，仅执行期间有值", nullable = true)
        Verification verification
) {
    public record Verification(String operation, String label, String location,
            @Schema(description = "本次核验开始时间，Unix 毫秒") long started,
            @JsonProperty("timeout_ms") @Schema(description = "轮询预算毫秒，单次核验没有轮询预算", nullable = true) Long timeoutMs,
            int rounds, @Schema(description = "本次核验已发起的强制目录读取次数") int forced, String error,
            @Schema(description = "本轮已匹配的文件数") int matched,
            @Schema(description = "本轮计划核对文件数，无文件计数时为 0") int total) {}


    @Schema(description = "整理批次，来源与目标按下标对应，目录操作只记目录。时间为 Unix 毫秒")
    public record Batch(String key, String operation, List<String> sources, List<String> targets,
                        long registered,
                        @Schema(description = "收到调用回执时间，未观测时为 null", nullable = true) Long returned,
                        @Schema(description = "清单匹配时间，未确认时为 null", nullable = true) Long confirmed,
                        @Schema(description = "写入前核对未通过，未执行本次写入") boolean blocked) {}

    @Schema(description = "作品、季集及文件取舍的核验依据")
    public record Check(String key, String label, @Schema(description = "PASS、WARN 或 CONFLICT") String result, String reason) {}

    @Schema(description = "文件计划及逐项核验结果，缺少证据的交付项为 UNKNOWN")
    public record File(
            @Schema(description = "原计划编号，历史交付无计划时为 null", nullable = true) Integer ordinal,
            @Schema(description = "原始文件路径，历史交付无原路径时为 null", nullable = true)
            @JsonProperty("source_path") String sourcePath,
            @Schema(description = "目标文件名，没有目标时为 null", nullable = true)
            @JsonProperty("target_name") String targetName,
            @Schema(description = "精确字节数，历史交付未记录时为 null", nullable = true) Long bytes,
            @Schema(description = "集号，非分集或未识别时为 null", nullable = true) Integer episode,
            @Schema(description = "VIDEO、SUBTITLE、RETAIN（暂存原件）、DISCARD 或 UNKNOWN") String kind,
            @Schema(description = "文件取舍原因，历史无计划时为 null", nullable = true) String reason,
            @Schema(description = "CD2 挂载核验，普通入库为 SKIPPED，其他为 PENDING、UNKNOWN、FAILED 或 VERIFIED") String mount,
            @Schema(description = "STRM 指针核验，PENDING、UNKNOWN、FAILED 或 VERIFIED") String strm,
            @Schema(description = "Emby 精确收录，PENDING、UNKNOWN、FAILED 或 VERIFIED") String emby,
            @Schema(description = "挂载差异，无记录时为 null", nullable = true) @JsonProperty("mount_issue") String mountIssue,
            @Schema(description = "指针文件名或冲突入口，无记录时为 null", nullable = true) @JsonProperty("pointer_name") String pointerName
    ) {}
}
