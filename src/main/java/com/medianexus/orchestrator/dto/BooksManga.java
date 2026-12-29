package com.medianexus.orchestrator.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;

import java.util.List;

public final class BooksManga {
    private BooksManga() {}

    public enum Group { VOLUME, CHAPTER, EXTRA }
    public enum Stock { MISSING, OWNED, OTHER, AMBIGUOUS, UNKNOWN }

    @Schema(description = "漫画来源中的作品")
    public record Book(@Schema(nullable = true, description = "已知数字书号，与 candidateId 二选一") String bookId,
                       @Schema(nullable = true, description = "仅限查看分卷的站内作品标识") String candidateId,
                       String title,
                       @Schema(hidden = true) @JsonProperty(access = JsonProperty.Access.WRITE_ONLY) String coverUrl) {
        @JsonProperty("hasCover")
        public boolean hasCover() { return coverUrl != null; }
    }
    @Schema(description = "漫画搜索结果")
    public record Search(List<Book> books) {}
    @Schema(description = "原站 JPEG 封面，最多 1 MiB")
    public record Cover(String base64) {}
    @Schema(description = "独立的正卷、话包或番外及库存核对结果")
    public record Volume(String itemId, String label, Group group, Stock stock,
                         @Schema(nullable = true, description = "原站未明确标注大小时为空") Long sizeBytes) {}
    @Schema(description = "漫画分卷和本次可确认的剩余额度")
    public record Catalog(List<Volume> volumes, boolean automaticEligible,
                          @Schema(nullable = true, description = "无法确认剩余额度时为空") Long remainingBytes,
                          @Schema(hidden = true) @JsonProperty(access = JsonProperty.Access.WRITE_ONLY) String coverUrl) {
        public Catalog(List<Volume> volumes, boolean automaticEligible, Long remainingBytes) {
            this(volumes, automaticEligible, remainingBytes, null);
        }

        @JsonProperty("hasCover")
        public boolean hasCover() { return coverUrl != null; }
    }
    public record ResolvedCatalog(String bookId, Catalog catalog) {}
    @Schema(description = "按作品独立保存两个开关；首次均关闭")
    public record Preference(@NotNull @Pattern(regexp = "[1-9][0-9]{0,11}") String bookId,
                             @NotNull Boolean follow, @NotNull Boolean autoDownload) {}
    @Schema(description = "分卷与当前管理员的订阅设置")
    public record Details(Catalog catalog, Preference preference, String automaticMessage) {}

    @Schema(description = "Suwayomi 已安装的在线漫画源")
    public record OnlineSource(String id, String name, String lang, String displayName) {}
    @Schema(description = "在线漫画源列表")
    public record OnlineSources(List<OnlineSource> sources) {}
    @Schema(description = "在线漫画搜索单条结果")
    public record OnlineMangaItem(long mangaId, String sourceId, String sourceName, String title,
                                  boolean hasCover, boolean inLibrary, List<String> categories) {}
    @Schema(description = "在线漫画搜索单源告警")
    public record OnlineSearchWarning(String sourceId, String sourceName, String message) {}
    @Schema(description = "在线漫画多源并发搜索结果")
    public record OnlineSearch(List<OnlineMangaItem> items, List<OnlineSearchWarning> warnings) {}
    @Schema(description = "在线漫画原封面（Base64）")
    public record OnlineCover(String base64, String contentType) {}
    @Schema(description = "在线漫画章节概况与轻量画质抽检")
    public record OnlineInspect(long mangaId, String title, String author, String status,
                                int chapterCount, @Schema(nullable = true) String latestChapter,
                                boolean inLibrary, List<String> categories,
                                boolean qualityAvailable,
                                @Schema(nullable = true) Integer sampleWidth,
                                @Schema(nullable = true) Integer sampleHeight,
                                @Schema(nullable = true) Long sampleBytes,
                                @Schema(nullable = true) String sampleFormat,
                                @Schema(nullable = true) String qualityNote) {}
    @Schema(description = "在线漫画订阅/退订请求")
    public record OnlineSubscribeRequest(@NotNull @Min(1) Long mangaId, @NotNull Boolean subscribe) {}
    @Schema(description = "在线漫画订阅状态结果")
    public record OnlineSubscribeResult(long mangaId, boolean inLibrary, List<String> categories) {}
}
