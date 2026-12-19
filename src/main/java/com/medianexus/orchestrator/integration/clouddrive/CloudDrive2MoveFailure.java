package com.medianexus.orchestrator.integration.clouddrive;

import io.grpc.Metadata;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** CD2 的 gRPC 状态和操作结果都不是上游 HTTP 状态。仅提取明确标注的字段，不输出原文或路径。 */
public final class CloudDrive2MoveFailure extends CloudDrive2ClientException {
    private static final Logger log = LoggerFactory.getLogger(CloudDrive2MoveFailure.class);
    private static final Pattern HTTP = Pattern.compile(
            "(?i)\\b(?:HTTP(?:/\\d(?:\\.\\d)?)?|WebDAV|upstream)\\s*(?:response\\s*)?(?:status(?:\\s*code)?|code)?[ :=]+([45]\\d{2})\\b");
    private static final Metadata.Key<String> REQUEST_ID = Metadata.Key.of("x-request-id", Metadata.ASCII_STRING_MARSHALLER);
    private final boolean transportUncertain;
    private boolean responded;

    void serverResponded() { responded = true; }

    boolean returnedError() {
        return !transportUncertain && (getCause() == null || responded && getStatusCode() == Status.Code.INTERNAL
                && getCause().getCause() == null);
    }

    private final String reference = UUID.randomUUID().toString();

    private CloudDrive2MoveFailure(String message, Status.Code code, Throwable cause, String description) {
        super(message, code, cause);
        transportUncertain = description.contains("timeout") || description.contains("timed out")
                || description.contains("deadline") || description.contains("cancel") || description.contains("connection")
                || description.contains("transport") || description.contains("broken pipe") || description.contains("eof");
    }

    static CloudDrive2MoveFailure recordFailure(StatusRuntimeException rpc, String description,
                                                int count, long started) {
        var code = rpc == null ? Status.Code.UNKNOWN : rpc.getStatus().getCode();
        String text = description == null ? "" : description.toLowerCase(Locale.ROOT);
        var http = HTTP.matcher(text);
        String status = http.find() ? http.group(1) : "未提供";
        String reason = reason(text);
        var failure = new CloudDrive2MoveFailure("CD2 移动" + (rpc == null ? "被拒绝" : "请求异常 " + code)
                + " · " + reason + " · HTTP " + status, code, rpc, text);
        String requestId = rpc == null || rpc.getTrailers() == null ? null : rpc.getTrailers().get(REQUEST_ID);
        // 只接收专用响应字段中的 UUID，不透传任意响应头或自由文本。
        if (requestId == null || !requestId.matches("(?i)[a-f0-9]{8}-(?:[a-f0-9]{4}-){3}[a-f0-9]{12}"))
            requestId = "未提供";
        log.warn("CD2 MoveFile failure ref={} count={} elapsedMs={} grpc={} result={} reportedHttp={} reason={} cd2RequestId={}",
                failure.reference, count, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started),
                rpc == null ? "OK" : code, rpc == null ? "REJECTED" : "RPC_ERROR", status, reason, requestId);
        return failure;
    }

    private static String reason(String text) {
        if (text.contains("already exists") || text.contains("conflict")) return "目标冲突";
        if (text.contains("not found") || text.contains("no such file")) return "路径未找到";
        if (text.contains("permission denied") || text.contains("forbidden")) return "访问被拒绝";
        if (text.contains("too many requests") || text.contains("rate limit")) return "请求受限";
        if (text.contains("deadline exceeded") || text.contains("timeout")) return "请求超时";
        if (text.contains("internal server error")) return "服务内部错误";
        if (text.contains("connection reset")) return "连接重置";
        if (text.contains("insufficient storage")) return "空间不足";
        return text.isBlank() ? "未提供错误详情" : "未识别的错误";
    }

    public String summary() {
        return getMessage() + " · 诊断编号 " + reference;
    }
}
