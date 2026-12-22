package com.medianexus.orchestrator.integration.clouddrive;

import static org.assertj.core.api.Assertions.*;
import com.medianexus.orchestrator.config.CloudDrive2Properties;
import com.medianexus.orchestrator.integration.clouddrive.proto.*;
import io.grpc.Server;
import io.grpc.ServerBuilder;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class CloudDrive2ListRetryTest {
    private CloudDrive2GrpcClient client(Server server) {
        var properties = new CloudDrive2Properties();
        properties.setOrganizationEnabled(true); properties.setHost("127.0.0.1");
        properties.setPort(server.getPort()); properties.setApiToken("test");
        properties.setOperationTimeout(Duration.ofSeconds(12));
        return new CloudDrive2GrpcClient(properties);
    }

    @Test void retriesTransientDavListAndDiscardsPartialStream() throws Exception {
        var calls = new AtomicInteger();
        var server = ServerBuilder.forPort(0).addService(new CloudDriveFileSrvGrpc.CloudDriveFileSrvImplBase() {
            @Override public void getSubFiles(ListSubFileRequest request, StreamObserver<SubFilesReply> response) {
                assertThat(request.getForceRefresh()).isTrue();
                int attempt = calls.incrementAndGet();
                response.onNext(SubFilesReply.newBuilder().addSubFiles(CloudDriveFile.newBuilder()
                        .setName(attempt == 1 ? "partial.mp4" : "complete.mp4").setSize(42)).build());
                if (attempt == 1) response.onError(Status.UNKNOWN.withDescription("decode error: list response code not 207").asRuntimeException());
                else response.onCompleted();
            }
        }).build().start();
        var client = client(server);
        try {
            assertThat(client.list("/WebDAV/title", true)).extracting(CloudDrive2FileEntry::name).containsExactly("complete.mp4");
            assertThat(calls.get()).isEqualTo(2);
        } finally { client.close(); server.shutdownNow(); }
    }

    @Test void boundsRepeatedDavFailuresAndNeverRetriesPermissionOrNonDavInternalErrors() throws Exception {
        var calls = new AtomicInteger();
        var server = ServerBuilder.forPort(0).addService(new CloudDriveFileSrvGrpc.CloudDriveFileSrvImplBase() {
            @Override public void getSubFiles(ListSubFileRequest request, StreamObserver<SubFilesReply> response) {
                calls.incrementAndGet();
                if (request.getPath().equals("/non-dav-internal")) {
                    response.onError(Status.INTERNAL.withDescription("unexpected backend error").asRuntimeException());
                    return;
                }
                response.onError((request.getPath().equals("/denied") ? Status.PERMISSION_DENIED : Status.INTERNAL)
                        .withDescription("decode error: list response code not 207").asRuntimeException());
            }
        }).build().start();
        var client = client(server);
        try {
            assertThatThrownBy(() -> client.list("/transient", true)).isInstanceOf(CloudDrive2ClientException.class);
            assertThat(calls.get()).isEqualTo(5);
            calls.set(0);
            assertThatThrownBy(() -> client.list("/denied", true)).isInstanceOf(CloudDrive2ClientException.class);
            assertThat(calls.get()).isEqualTo(1);
            calls.set(0);
            assertThatThrownBy(() -> client.list("/non-dav-internal", true)).isInstanceOf(CloudDrive2ClientException.class);
            assertThat(calls.get()).isEqualTo(1);
        } finally { client.close(); server.shutdownNow(); }
    }

    @Test void neverRetriesMoveEvenWithTheSameDavError() throws Exception {
        var calls = new AtomicInteger();
        var server = ServerBuilder.forPort(0).addService(new CloudDriveFileSrvGrpc.CloudDriveFileSrvImplBase() {
            @Override public void moveFile(MoveFileRequest request, StreamObserver<FileOperationResult> response) {
                calls.incrementAndGet();
                response.onError(Status.INTERNAL.withDescription("decode error: list response code not 207").asRuntimeException());
            }
        }).build().start();
        var client = client(server);
        try {
            assertThatThrownBy(() -> client.move(List.of("/source/file.mp4"), "/target")).isInstanceOf(CloudDrive2ClientException.class);
            assertThat(calls.get()).isEqualTo(1);
        } finally { client.close(); server.shutdownNow(); }
    }
}
