package com.medianexus.orchestrator.dto.taskcenter.response;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.Locale;

@Schema(description = "按原任务同一快照判定的用户状态与业务阶段")
public record IngestDisplay(
        @Schema(description = "RUNNING、WAITING、ERROR、DONE 或 STOPPED") String state,
        @Schema(description = "CREATE、DOWNLOAD、ORGANIZE、DELIVER、FINISH 或 UNKNOWN") String step) {

    public static IngestDisplay of(String status, String stage) {
        String raw = status == null ? "" : status;
        String phase = stage == null ? "" : stage.toLowerCase(Locale.ROOT);
        String state = switch (phase) {
            case "cancelled", "rejected" -> "STOPPED";
            case "review", "stopped", "delivery_failed", "organization_identity_isolated" -> "ERROR";
            default -> switch (raw) {
                case "FAILED", "INTERRUPTED", "PARTIAL_SUCCESS" -> "ERROR";
                case "SUCCEEDED" -> "DONE";
                case "PENDING", "SUBMITTED", "DOWNLOADING", "ORGANIZING" ->
                        phase.endsWith("_confirm") ? "WAITING" : "RUNNING";
                default -> "ERROR";
            };
        };
        return new IngestDisplay(state, "DONE".equals(state) ? "FINISH" : step(raw, phase));
    }

    private static String step(String status, String phase) {
        return switch (phase) {
            case "created", "submitted", "planning", "submission_safety", "ltx_ready", "ltx_submit_intent",
                    "forum_queued", "forum_reading", "forum_manual" -> "CREATE";
            case "cancelled", "download", "downloading", "download_recovery", "download_unsettled", "scheduling",
                    "ltx_downloading", "forum_downloading", "forum_extracting" -> "DOWNLOAD";
            case "identity_confirm", "replace_confirm", "missing_confirm", "review", "rejected", "stopped",
                    "organizing", "organize", "pilot_reconciliation", "organization_recovery", "organization_recovery_evidence", "organization_identity_isolated",
                    "ltx_downloaded", "ltx_verified", "ltx_backup_intent", "ltx_backed_up", "ltx_move_intent",
                    "ltx_moved", "ltx_rename_intent", "ltx_published", "ltx_restore_original_intent",
                    "forum_deduplicating", "forum_organizing" -> "ORGANIZE";
            case "delivery", "delivery_failed", "strm_delivery", "mount", "strm", "emby", "complete",
                    "ltx_delivery_intent", "ltx_delivering", "ltx_delivered", "ltx_delete_backup_intent",
                    "ltx_backup_deleted", "ltx_delete_temp_intent", "ltx_temp_deleted",
                    "forum_wait_mount", "forum_strm", "forum_emby", "forum_artwork" -> "DELIVER";
            case "ltx_done", "forum_done", "done", "succeeded" -> "PARTIAL_SUCCESS".equals(status) ? "DELIVER" : "FINISH";
            default -> switch (status) {
                case "PENDING", "SUBMITTED" -> "CREATE";
                case "DOWNLOADING" -> "DOWNLOAD";
                case "ORGANIZING" -> "ORGANIZE";
                case "PARTIAL_SUCCESS" -> "DELIVER";
                default -> "failed".equals(phase) || "interrupted".equals(phase) ? "DOWNLOAD" : "UNKNOWN";
            };
        };
    }
}
