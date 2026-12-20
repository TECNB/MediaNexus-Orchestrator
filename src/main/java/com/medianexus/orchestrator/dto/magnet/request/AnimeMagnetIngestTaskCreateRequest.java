package com.medianexus.orchestrator.dto.magnet.request;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Positive;

@Schema(description = "动漫整季 magnet 导入任务创建请求")
public record AnimeMagnetIngestTaskCreateRequest(
        @Schema(description = "整季 magnet 链接，必须包含 btih hash")
        @NotBlank(message = "magnet 链接不能为空")
        String magnet,
        @Schema(description = "历史 Bangumi 条目 id；TMDB 搜索提交时可不传", requiredMode = Schema.RequiredMode.NOT_REQUIRED, nullable = true)
        @JsonProperty("bgm_id")
        String bgmId,
        @Schema(description = "Bangumi 条目地址；可不传", requiredMode = Schema.RequiredMode.NOT_REQUIRED, nullable = true)
        @JsonProperty("bgm_url")
        String bgmUrl,
        @Schema(description = "导入任务使用的展示标题；未提供时回退到中文名或原名", requiredMode = Schema.RequiredMode.NOT_REQUIRED, nullable = true)
        String title,
        @Schema(description = "Bangumi 中文名；可不传", requiredMode = Schema.RequiredMode.NOT_REQUIRED, nullable = true)
        @JsonProperty("name_cn")
        String nameCn,
        @Schema(description = "Bangumi 原名；可不传", requiredMode = Schema.RequiredMode.NOT_REQUIRED, nullable = true)
        String name,
        @Schema(description = "季度编号，未传时默认 1")
        @Min(value = 0, message = "季数无效")
        @JsonProperty("season_number")
        Integer seasonNumber,
        @Schema(description = "兼容旧前端字段；动漫入库保存路径固定使用中文或展示标题渲染", requiredMode = Schema.RequiredMode.NOT_REQUIRED, nullable = true)
        @JsonProperty("themoviedb_name")
        String themoviedbName,
        @Schema(description = "TMDB 剧集 id；来自统一目录搜索结果", requiredMode = Schema.RequiredMode.NOT_REQUIRED, nullable = true)
        @JsonProperty("tmdb_id")
        @Positive(message = "TMDB id 必须大于 0")
        Integer tmdbId,
        @Schema(description = "显式接受未取得文件表的风险；默认 false，不能绕过已知冲突或整理不安全")
        @JsonProperty("accept_unverified_risk")
        boolean acceptUnverifiedRisk,
        @JsonProperty("pack_ref") String packRef
) {
    public AnimeMagnetIngestTaskCreateRequest(String magnet, String bgmId, String bgmUrl, String title,
            String nameCn, String name, Integer seasonNumber, String themoviedbName, Integer tmdbId, boolean risk) {
        this(magnet, bgmId, bgmUrl, title, nameCn, name, seasonNumber, themoviedbName, tmdbId, risk, null);
    }


    public AnimeMagnetIngestTaskCreateRequest(String magnet, String bgmId, String bgmUrl, String title,
            String nameCn, String name, Integer seasonNumber, String themoviedbName, Integer tmdbId) {
        this(magnet, bgmId, bgmUrl, title, nameCn, name, seasonNumber, themoviedbName, tmdbId, false);
    }

    public AnimeMagnetIngestTaskCreateRequest(
            String magnet,
            String bgmId,
            String bgmUrl,
            String title,
            String nameCn,
            String name,
            Integer seasonNumber,
            String themoviedbName
    ) {
        this(magnet, bgmId, bgmUrl, title, nameCn, name, seasonNumber, themoviedbName, null);
    }
}
