package com.medianexus.orchestrator.dto.books;

import com.fasterxml.jackson.annotation.JsonAnySetter;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.util.List;
import java.util.Map;

@Schema(description = "书库入库任务，时间为 Unix 毫秒")
public record BooksTask(String taskId, Source source, long createdAt, boolean replaceExisting, List<Item> items) {
    public enum Source {
        KXO("manga", "KXO:[1-9][0-9]{0,11}:[1-9][0-9]{0,11}"),
        ZLIBRARY("novels", "nov_[a-f0-9]{32}"), LIGHT_NOVEL("novels", "nov_[a-f0-9]{32}"),
        QUARK("quark", "[a-f0-9]{64}");

        public final String module;
        private final String pattern;

        Source(String module, String pattern) { this.module = module; this.pattern = pattern; }
        public boolean accepts(String id) { return id != null && id.matches(pattern); }
    }

    public enum Stage { DOWNLOAD, INSPECT, PUBLISH, REFRESH }
    public enum State { QUEUED, RUNNING, VERIFY, REVIEW, FAILED, BLOCKED, DONE }

    @Schema(description = "由书目或网盘返回的选择，不接受链接或路径")
    public record Selection(@NotNull Source source, @NotNull @Size(min = 1, max = 200) List<String> itemIds,
                            @Schema(description = "缺省保留原件，仅明确确认升级时开启", nullable = true,
                                    requiredMode = Schema.RequiredMode.NOT_REQUIRED) Boolean replaceExisting) {
        @JsonAnySetter public void rejectUnknown(String key, Object value) {
            throw new IllegalArgumentException("不支持的提交字段");
        }
        public boolean replacing() { return Boolean.TRUE.equals(replaceExisting); }
    }

    @Schema(description = "单个选择的当前进度与各阶段累计用时（毫秒）")
    public record Item(int ordinal, @Schema(description = "DOWNLOAD、INSPECT、PUBLISH、REFRESH") Stage stage,
                       @Schema(description = "QUEUED、RUNNING、VERIFY、REVIEW、FAILED、BLOCKED、DONE") State state,
                       @Schema(description = "仍有排队、执行或自动核实中的操作") boolean pending,
                       Map<Stage, Long> elapsedMs,
                       @Schema(description = "未确认下载时为 null", nullable = true) Long sizeBytes) {}

    @Schema(description = "来源或书架的实时连接状态")
    public record Status(String source, boolean available, String message) {}
}
