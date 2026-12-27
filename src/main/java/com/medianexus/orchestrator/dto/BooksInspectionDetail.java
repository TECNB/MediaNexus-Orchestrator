package com.medianexus.orchestrator.dto;

import io.swagger.v3.oas.annotations.media.Schema;

import java.util.List;

@Schema(description = "任务中已执行检查的项目，尚无记录时为空列表")
public record BooksInspectionDetail(List<Item> items) {
    @Schema(description = "单本书或单卷的检查与入库结果")
    public record Item(String itemId,
                       @Schema(description = "检查状态：READY、REVIEW、FAILED、PUBLISHED 或 DONE") String status,
                       String message, Report details) { }

    @Schema(description = "文件实测结果、核对依据、修复差异及未解决的问题")
    public record Report(@Schema(description = "阅读顺序内的文档数，不代表章节数") int documents,
                         @Schema(description = "文档中引用图片的次数") int images,
                         List<String> checks, List<String> changes, List<String> issues,
                         @Schema(description = "是否已对修复副本执行复验") boolean rechecked) { }
}
