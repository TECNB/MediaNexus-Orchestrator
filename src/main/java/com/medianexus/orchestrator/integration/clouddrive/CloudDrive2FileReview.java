package com.medianexus.orchestrator.integration.clouddrive;

import io.grpc.Status;

/** 同一份差额核验结果用于只读检查和任务待核查提示。 */
public final class CloudDrive2FileReview extends CloudDrive2ClientException {
    public CloudDrive2FileReview(String detail) {
        super(detail, Status.Code.FAILED_PRECONDITION, null);
    }
}
