package com.medianexus.orchestrator.service;

import com.medianexus.orchestrator.common.response.ApiResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import java.time.LocalDate;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/admin/automation/forum95")
@Tag(name="色花堂自动化")
public class ForumController {
    private final AuthService auth;
    private final ForumStore store;
    ForumController(AuthService auth, ForumStore store){this.auth=auth;this.store=store;}
    record Range(LocalDate first,LocalDate last,int quota){}
    record Action(String batch,long tid){}

    @GetMapping @Operation(summary="读取排行与入库记录")
    public ApiResponse<ForumStore.View> view(@RequestParam(required=false) String batch){
        auth.requireAdminUser();return ApiResponse.success(store.view(batch));
    }
    @PostMapping("/settings") @Operation(summary="保存每日入库规则")
    public ApiResponse<Boolean> settings(@Valid @RequestBody ForumStore.Settings config){
        auth.requireAdminUser();store.configure(config);return ApiResponse.success(true);
    }
    @PostMapping("/collect") @Operation(summary="生成历史区间榜单或为预览榜单指定入库数量")
    public ApiResponse<String> collect(@RequestBody Range range){
        auth.requireAdminUser();
        String id=store.createHistory(range.first,range.last,range.quota);
        if(range.quota>0)store.db.update("UPDATE forum_windows SET quota=? WHERE id=? AND quota=0",range.quota,id);
        return ApiResponse.success(id);
    }
    @PostMapping("/resume") @Operation(summary="完成人工验证后恢复任务")
    public ApiResponse<Boolean> resume(){
        auth.requireAdminUser();store.db.update("UPDATE forum_settings SET paused=0 WHERE id=1");
        return ApiResponse.success(true);
    }
    @PostMapping("/manual") @Operation(summary="按帖子手动入库，包括合集")
    public ApiResponse<Boolean> manual(@RequestBody Action a){
        auth.requireAdminUser();store.manual(a.batch,a.tid);return ApiResponse.success(true);
    }
    @PostMapping("/retry") @Operation(summary="重试失败的采集或单帖")
    public ApiResponse<Boolean> retry(@RequestBody Action a){
        auth.requireAdminUser();
        if(a.tid!=0)store.retry(a.tid);
        else if(store.db.update("UPDATE forum_windows SET state='QUEUED' WHERE id=? AND state='FAILED'",a.batch)==0)
            throw ForumStore.invalid("没有可重试的失败任务");
        return ApiResponse.success(true);
    }
}
