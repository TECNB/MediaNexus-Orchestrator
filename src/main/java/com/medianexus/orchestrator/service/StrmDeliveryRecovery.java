package com.medianexus.orchestrator.service;

import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.medianexus.orchestrator.integration.openlist.OpenListClient;
import com.medianexus.orchestrator.mapper.AdultMagnetIngestTaskMapper;
import com.medianexus.orchestrator.mapper.AdultMagnetIngestTaskLogMapper;
import com.medianexus.orchestrator.mapper.JavMetadataQueueMapper;
import com.medianexus.orchestrator.model.AdultMagnetIngestTask;
import com.medianexus.orchestrator.model.AdultMagnetIngestTaskLog;
import com.medianexus.orchestrator.service.settings.targets.IngestTargetRegistry;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.springframework.stereotype.Service;

/** Administrator recovery resumes delivery from the original durable publication targets, never a download. */
@Service
public class StrmDeliveryRecovery {
    private final AuthService auth;
    private final AdultMagnetIngestTaskMapper tasks;
    private final AdultMagnetIngestTaskLogMapper logs;
    private final JavMetadataQueueMapper metadata;
    private final IngestTargetRegistry targets;
    private final OpenListClient openList;
    private final StrmDeliveryService delivery;

    public StrmDeliveryRecovery(AuthService auth, AdultMagnetIngestTaskMapper tasks,
            AdultMagnetIngestTaskLogMapper logs, JavMetadataQueueMapper metadata,
            IngestTargetRegistry targets, OpenListClient openList, StrmDeliveryService delivery) {
        this.auth = auth; this.tasks = tasks; this.logs = logs; this.metadata = metadata;
        this.targets = targets; this.openList = openList; this.delivery = delivery;
    }
    @org.springframework.transaction.annotation.Transactional

    public void recoverAdult(String taskId) {
        auth.requireAdminUser();
        AdultMagnetIngestTask task = tasks.selectById(taskId);
        if (task == null || !Set.of("SUCCEEDED", "PARTIAL_SUCCESS", "FAILED", "INTERRUPTED").contains(task.getStatus()))
            throw new IllegalStateException("原任务不存在或仍在执行，不允许恢复交付");
        if (AdultRclonePilot.SOURCE.equals(task.getSourceType())) {
            String saved = delivery.status("adult", taskId);
            if (!Set.of("FAILED", "COMPLETE").contains(saved == null ? "" : saved))
                throw new IllegalStateException("试点尚无可恢复的正式交付清单；请先核实原任务的下载或整理");
            markRecovering(task, "原 rclone 交付清单");
            delivery.resumeSaved("adult", taskId);
            return;
        }
        if ("MANUAL_MAGNET".equals(task.getSourceType()) && tasks.selectCount(
                new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<AdultMagnetIngestTask>()
                        .eq(AdultMagnetIngestTask::getId, taskId)
                        .inSql(AdultMagnetIngestTask::getId, com.medianexus.orchestrator.mapper.AdultPublicationMapper.TASK_IDS)) > 0) {
            String saved = delivery.status("adult", taskId);
            if (!"FAILED".equals(saved) && !"COMPLETE".equals(saved))
                throw new IllegalStateException("原批次没有可恢复的正式交付清单");
            markRecovering(task, "原批次交付清单");
            delivery.resumeSaved("adult", taskId);
            return;
        }
        var binding = targets.bindingForPath("ADULT", task.getTargetPath()).orElseThrow();
        var registered = metadata.targetsForTask(taskId);
        if (registered.isEmpty()) throw new IllegalStateException("原任务没有正式发布清单，不允许猜测交付文件");
        List<StrmDeliveryService.Video> videos = new ArrayList<>();
        for (var target : registered) {
            Path output = Path.of(target.strmPath());
            Path root = Path.of(binding.strmRootPath());
            if (!output.isAbsolute() || !output.equals(output.normalize()) || !output.startsWith(root)
                    || !output.toString().endsWith(".strm")) throw new IllegalStateException("原交付路径不在登记的输出根内");
            Path relative = root.relativize(output);
            Path sourceParent = Path.of(binding.rootPath()).resolve(relative).getParent();
            String stem = output.getFileName().toString().replaceFirst("\\.strm$", "");
            var matches = openList.listFiles(sourceParent.toString(), true).stream()
                    .filter(file -> !Boolean.TRUE.equals(file.isDir()) && file.size() != null && file.size() > 0)
                    .filter(file -> {
                        int dot = file.name().lastIndexOf('.');
                        return dot > 0 && file.name().substring(0, dot).equals(stem)
                                && (VideoFileExtensions.isVideo(file.name())
                                    || Set.of("iso", "mpg", "rm").contains(
                                            file.name().substring(dot + 1).toLowerCase(java.util.Locale.ROOT)));
                    }).toList();
            if (matches.size() != 1) throw new IllegalStateException("原正式视频缺失或同名多格式歧义，停止恢复");
            var file = matches.get(0);
            String source = sourceParent.resolve(file.name()).toString();
            if (!source.startsWith(task.getTargetPath() + "/")) throw new IllegalStateException("正式视频超出原任务目标");
            videos.add(new StrmDeliveryService.Video(source, file.size()));
        }
        String terminal = task.getFailedCount() != null && task.getFailedCount() > 0 ? "PARTIAL_SUCCESS" : "SUCCEEDED";
        markRecovering(task, "formalVideos=" + videos.size());
        delivery.resume("ADULT", task.getTargetPath(), videos,
                new StrmDeliveryService.Completion("adult", taskId, terminal, 0, 0));
    }

    private void markRecovering(AdultMagnetIngestTask task, String detail) {
        String taskId = task.getId();
        String original = task.getStatus();
        if (tasks.update(new LambdaUpdateWrapper<AdultMagnetIngestTask>()
                .eq(AdultMagnetIngestTask::getId, taskId).eq(AdultMagnetIngestTask::getStatus, original)
                .set(AdultMagnetIngestTask::getStatus, "ORGANIZING")
                .set(AdultMagnetIngestTask::getStage, "strm_delivery")
                .set(AdultMagnetIngestTask::getFinishedAt, null)) != 1)
            throw new IllegalStateException("原任务状态已变化");
        AdultMagnetIngestTaskLog event = new AdultMagnetIngestTaskLog();
        event.setTaskId(taskId); event.setLevel("INFO"); event.setStage("delivery_recovery");
        event.setMessage("管理员恢复正式交付；未重新下载或移动文件");
        event.setDetail("previousStatus=" + original + ", " + detail);
        event.setCreatedAt(LocalDateTime.now()); logs.insert(event);
        metadata.recoverFailedTask(taskId);
        metadata.recoverFailedSources(taskId);
    }
}
