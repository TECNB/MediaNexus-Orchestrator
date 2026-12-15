package com.medianexus.orchestrator.integration.clouddrive;

import io.grpc.Status;

/** 仅用于暂存文件改名核验，避免将仍在原名的文件报告为计划外文件。 */
public final class CloudDrive2RenameReview extends CloudDrive2ClientException {
    public CloudDrive2RenameReview(String detail) {
        super(detail, Status.Code.FAILED_PRECONDITION, null);
    }
}
