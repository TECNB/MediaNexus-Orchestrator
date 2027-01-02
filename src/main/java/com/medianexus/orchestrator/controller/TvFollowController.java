package com.medianexus.orchestrator.controller;

import com.medianexus.orchestrator.common.response.ApiResponse;
import com.medianexus.orchestrator.service.AuthService;
import com.medianexus.orchestrator.service.TvFollow;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.constraints.Positive;
import java.util.List;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;

@Tag(name="电视剧追更")
@Validated
@RestController
@RequestMapping("/api/v1/resources/series/follow")
public class TvFollowController {
    private final AuthService auth;
    private final TvFollow follow;

    public TvFollowController(AuthService auth, TvFollow follow) {
        this.auth=auth;
        this.follow=follow;
    }

    @GetMapping
    @Operation(summary="读取电视剧追更及上次库存快照")
    public ApiResponse<List<TvFollow.View>> list() {
        auth.requireAdminUser();
        return ApiResponse.success(follow.list());
    }

    @PutMapping("/{tmdb}/{season}")
    @Operation(summary="按 TMDB 剧集及季度订阅，重复请求保留原规则，仅自动补齐有中文标记的 1080p 缺集")
    public ApiResponse<TvFollow.View> add(@PathVariable @Positive int tmdb,@PathVariable @Positive int season) {
        return ApiResponse.success(follow.add(tmdb,season,auth.requireAdminUser().getId()));
    }

    @DeleteMapping("/{tmdb}/{season}")
    @Operation(summary="停止追更，保留已入库文件及在途任务")
    public ApiResponse<Boolean> remove(@PathVariable @Positive int tmdb,@PathVariable @Positive int season) {
        auth.requireAdminUser();
        follow.remove(tmdb,season);
        return ApiResponse.success(true);
    }
}
