package com.medianexus.orchestrator.integration.clouddrive;

import static org.assertj.core.api.Assertions.*;
import com.medianexus.orchestrator.config.CloudDrive2Properties;
import com.medianexus.orchestrator.integration.clouddrive.proto.*;
import io.grpc.ServerBuilder;
import io.grpc.stub.StreamObserver;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

class CloudDrive2GrpcClientBatchTest {
    @Test void onlyPhysicalWriterDependsOnCd2MutationRequests() throws Exception {
        // 检查编译后的类型引用，覆盖方法引用、通配符导入和内部类，排除协议生成代码。
        Path root = Path.of(CloudDrive2GrpcClient.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        Path app = root.resolve("com/medianexus/orchestrator");
        Path protocol = app.resolve("integration/clouddrive/proto");
        Path writer = app.resolve("integration/clouddrive/CloudDrive2GrpcClient.class");
        Path onboarding = app.resolve("integration/onboarding/CloudDriveAccountClient.class");
        var requests = List.of(CreateFolderRequest.class, RenameFileRequest.class, RenameFilesRequest.class,
                MoveFileRequest.class, MultiFileRequest.class);
        var used = new java.util.HashSet<Class<?>>();
        try (var classes = Files.walk(app)) {
            for (Path file : classes.filter(path -> !path.startsWith(protocol) && path.toString().endsWith(".class")).toList()) {
                String bytes = new String(Files.readAllBytes(file), java.nio.charset.StandardCharsets.ISO_8859_1);
                for (Class<?> request : requests) {
                    if (!bytes.contains(request.getName().replace('.', '/'))) continue;
                    // 账号接入只允许用单条 RenameFile 重命名刚创建的云盘根。
                    if (file.equals(onboarding) && request == RenameFileRequest.class) continue;
                    assertThat(file).as(request.getSimpleName()).isEqualTo(writer);
                    used.add(request);
                }
            }
        }
        assertThat(used).containsExactlyInAnyOrderElementsOf(requests);
    }

    @Test void stagedBatchIsOneSkipRequestAndDistinguishesServerErrorFromTimeout() throws Exception {
        var calls = new java.util.concurrent.CopyOnWriteArrayList<MoveFileRequest>();
        var server = ServerBuilder.forPort(0).addService(new CloudDriveFileSrvGrpc.CloudDriveFileSrvImplBase() {
            @Override public void moveFile(MoveFileRequest request, StreamObserver<FileOperationResult> response) {
                calls.add(request);
                response.onError((calls.size() == 1 ? io.grpc.Status.INTERNAL : io.grpc.Status.DEADLINE_EXCEEDED)
                        .asRuntimeException());
            }
        }).build().start();
        var properties = new CloudDrive2Properties();
        properties.setOrganizationEnabled(true);
        properties.setHost("127.0.0.1"); properties.setPort(server.getPort()); properties.setApiToken("test");
        var client = new CloudDrive2GrpcClient(properties);
        try {
            var paths = IntStream.range(0, 10).mapToObj(i -> "/stage/" + i).toList();
            for (boolean returned : List.of(true, false))
                assertThatThrownBy(() -> client.moveStagedBatch(paths, "/dest"))
                        .isInstanceOfSatisfying(CloudDrive2MoveFailure.class, ex -> assertThat(ex.returnedError()).isEqualTo(returned));
            assertThat(calls).hasSize(2).allSatisfy(request -> {
                assertThat(request.getConflictPolicy()).isEqualTo(MoveFileRequest.ConflictPolicy.Skip);
                assertThat(request.getTheFilePathsList()).isEqualTo(paths);
            });
        } finally {
            client.close();
            server.shutdownNow();
        }
    }

    @Test void allPhysicalWritesShareOneReceiptAndNeverRetryOrLogPrivateData() throws Exception {
        var calls = new java.util.concurrent.CopyOnWriteArrayList<String>();
        var accepted = FileOperationResult.newBuilder().setSuccess(true).build();
        var server = ServerBuilder.forPort(0).addService(new CloudDriveFileSrvGrpc.CloudDriveFileSrvImplBase() {
            @Override public void createFolder(CreateFolderRequest request, StreamObserver<CreateFolderResult> response) {
                calls.add("create");
                response.onNext(CreateFolderResult.newBuilder().setResult(accepted).build());
                response.onCompleted();
            }
            @Override public void renameFiles(RenameFilesRequest request, StreamObserver<FileOperationResult> response) {
                calls.add("rename");
                response.onNext(FileOperationResult.newBuilder().setErrorMessage("private-value").build());
                response.onCompleted();
            }
            @Override public void moveFile(MoveFileRequest request, StreamObserver<FileOperationResult> response) {
                calls.add(request.getConflictPolicy().name());
                response.onNext(accepted.toBuilder().addResultFilePaths("/private/moved").build());
                response.onCompleted();
            }
            @Override public void deleteFiles(MultiFileRequest request, StreamObserver<FileOperationResult> response) {
                calls.add("delete");
                response.onError(io.grpc.Status.UNAVAILABLE.withDescription("private-value").asRuntimeException());
            }
        }).build().start();
        var properties = new CloudDrive2Properties();
        properties.setOrganizationEnabled(true);
        properties.setHost("127.0.0.1"); properties.setPort(server.getPort()); properties.setApiToken("test");
        var client = new CloudDrive2GrpcClient(properties);
        var logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(CloudDrive2GrpcClient.class);
        var logs = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        logs.start();
        logger.addAppender(logs);
        try {
            client.createFolder("/private", "folder");
            assertThatThrownBy(() -> client.rename(List.of(new CloudDrive2RenameOperation("/private/a", "b"))))
                    .isInstanceOf(CloudDrive2ClientException.class).hasMessage("CloudDrive2 rename rejected");
            client.move(List.of("/private/a"), "/private/folder");
            assertThat(client.moveKeepingBoth("/private/b", "/private/folder")).containsExactly("/private/moved");
            assertThatThrownBy(() -> client.delete(List.of("/private/c")))
                    .isInstanceOfSatisfying(CloudDrive2ClientException.class, failure -> {
                        assertThat(failure.getStatusCode()).isEqualTo(io.grpc.Status.Code.UNAVAILABLE);
                        assertThat(failure.getMessage()).doesNotContain("private");
                    });
            assertThat(calls).containsExactly("create", "rename", "Skip", "Rename", "delete");
            assertThat(logs.list).extracting(event -> event.getFormattedMessage())
                    .allSatisfy(line -> assertThat(line).contains("count=1", "elapsedMs=").doesNotContain("private"))
                    .extracting(line -> line.substring(line.indexOf("result=")))
                    .containsExactly("result=ACCEPTED", "result=REJECTED", "result=ACCEPTED", "result=ACCEPTED", "result=UNAVAILABLE");
        } finally {
            logger.detachAppender(logs);
            logs.stop();
            client.close();
            server.shutdownNow();
        }
    }

    @Test void distinguishesRpcFailureFromRejectedMoveWithoutLeakingRemoteText() throws Exception {
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        var server = ServerBuilder.forPort(0).addService(new CloudDriveFileSrvGrpc.CloudDriveFileSrvImplBase() {
            @Override public void moveFile(MoveFileRequest request, StreamObserver<FileOperationResult> response) {
                if (calls.incrementAndGet() == 1) {
                    var trailers = new io.grpc.Metadata();
                    trailers.put(io.grpc.Metadata.Key.of("x-request-id", io.grpc.Metadata.ASCII_STRING_MARSHALLER),
                            "fd4b9e23-eb90-4a54-9ae4-aec4bb4c2770");
                    response.onError(io.grpc.Status.INTERNAL.withDescription(
                            "Internal Server Error token=private-value /private-path").asRuntimeException(trailers));
                    return;
                }
                response.onNext(FileOperationResult.newBuilder().setSuccess(false)
                        .setErrorMessage("WebDAV HTTP 409 Conflict https://private-path?signature=private-value").build());
                response.onCompleted();
            }
        }).build().start();
        var properties = new CloudDrive2Properties();
        properties.setOrganizationEnabled(true);
        properties.setHost("127.0.0.1"); properties.setPort(server.getPort()); properties.setApiToken("test");
        var client = new CloudDrive2GrpcClient(properties);
        try {
            assertThatThrownBy(() -> client.move(List.of("/private-path"), "/dest"))
                    .isInstanceOfSatisfying(CloudDrive2MoveFailure.class, failure -> {
                        assertThat(failure.getStatusCode()).isEqualTo(io.grpc.Status.Code.INTERNAL);
                        assertThat(failure.summary()).contains("INTERNAL", "服务内部错误", "HTTP 未提供", "诊断编号")
                                .doesNotContain("private", "HTTP 500");
                    });
            assertThatThrownBy(() -> client.moveKeepingBoth("/private-path", "/dest"))
                    .isInstanceOfSatisfying(CloudDrive2MoveFailure.class, failure ->
                            assertThat(failure.summary()).contains("被拒绝", "HTTP 409", "目标冲突").doesNotContain("private"));
            assertThat(calls.get()).isEqualTo(2);
        } finally { client.close(); server.shutdownNow(); }
    }

    @Test void boundsRenameAndMoveRequestsAndStopsAfterRejectedBatch() throws Exception {
        List<Integer> renames = new java.util.concurrent.CopyOnWriteArrayList<>(), moves = new java.util.concurrent.CopyOnWriteArrayList<>();
        var server = ServerBuilder.forPort(0).addService(new CloudDriveFileSrvGrpc.CloudDriveFileSrvImplBase() {
            @Override public void renameFiles(RenameFilesRequest request, StreamObserver<FileOperationResult> response) {
                renames.add(request.getRenameFilesCount());
                response.onNext(FileOperationResult.newBuilder().setSuccess(true).build()); response.onCompleted();
            }
            @Override public void moveFile(MoveFileRequest request, StreamObserver<FileOperationResult> response) {
                moves.add(request.getTheFilePathsCount());
                response.onNext(FileOperationResult.newBuilder().setSuccess(!request.getTheFilePaths(0).equals("/source/11.mkv")).build()); response.onCompleted();
            }
        }).build().start();
        var properties = new CloudDrive2Properties(); properties.setOrganizationEnabled(true);
        properties.setHost("127.0.0.1"); properties.setPort(server.getPort()); properties.setApiToken("test");
        var client = new CloudDrive2GrpcClient(properties);
        try {
            var paths = IntStream.rangeClosed(1, 65).mapToObj(i -> "/source/" + i + ".mkv").toList();
            client.rename(paths.stream().map(path -> new CloudDrive2RenameOperation(path, "new-" + path.substring(8))).toList());
            assertThat(renames).allMatch(count -> count <= 10);
            assertThat(renames.stream().mapToInt(Integer::intValue).sum()).isEqualTo(65);
            renames.clear();
            client.renameStaged(paths.stream().limit(8).map(path ->
                    new CloudDrive2RenameOperation(path, "new-" + path.substring(8))).toList());
            assertThat(renames).containsExactlyInAnyOrder(1, 1, 2, 1, 1, 2);
            assertThatThrownBy(() -> client.move(paths, "/target")).isInstanceOf(CloudDrive2ClientException.class);
            assertThat(moves).containsExactlyInAnyOrder(10, 10, 10, 10, 10, 10);
        } finally { client.close(); server.shutdownNow(); }
    }

    @Test void overlapsSixBalancedRequestsAndDrainsAcceptedWorkBeforeFailure() throws Exception {
        var entered = new java.util.concurrent.CountDownLatch(6);
        var release = new java.util.concurrent.CountDownLatch(1);
        var firstRejected = new java.util.concurrent.CountDownLatch(1);
        var requests = new java.util.concurrent.CopyOnWriteArrayList<Integer>();
        var server = ServerBuilder.forPort(0).addService(new CloudDriveFileSrvGrpc.CloudDriveFileSrvImplBase() {
            @Override public void moveFile(MoveFileRequest request, StreamObserver<FileOperationResult> response) {
                requests.add(request.getTheFilePathsCount()); entered.countDown();
                if (request.getTheFilePaths(0).equals("/source/1.mkv")) {
                    response.onNext(FileOperationResult.newBuilder().setSuccess(false).build());
                    response.onCompleted(); firstRejected.countDown(); return;
                }
                try { release.await(5, java.util.concurrent.TimeUnit.SECONDS); }
                catch (InterruptedException exception) { Thread.currentThread().interrupt(); }
                response.onNext(FileOperationResult.newBuilder().setSuccess(true).build()); response.onCompleted();
            }
        }).build().start();
        var properties = new CloudDrive2Properties(); properties.setOrganizationEnabled(true);
        properties.setHost("127.0.0.1"); properties.setPort(server.getPort()); properties.setApiToken("test");
        var client = new CloudDrive2GrpcClient(properties);
        var executor = java.util.concurrent.Executors.newSingleThreadExecutor();
        try {
            var call = executor.submit(() -> client.move(IntStream.rangeClosed(1, 65)
                    .mapToObj(i -> "/source/" + i + ".mkv").toList(), "/target"));
            assertThat(entered.await(2, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            assertThat(firstRejected.await(2, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            assertThat(call.isDone()).isFalse();
            release.countDown();
            assertThatThrownBy(() -> call.get(2, java.util.concurrent.TimeUnit.SECONDS))
                    .hasCauseInstanceOf(CloudDrive2ClientException.class);
            assertThat(requests).containsExactlyInAnyOrder(10, 10, 10, 10, 10, 10);
        } finally { release.countDown(); executor.shutdownNow(); client.close(); server.shutdownNow(); }
    }

    @Test void balancesElevenIndependentRenamesAcrossSixRequests() throws Exception {
        var entered = new java.util.concurrent.CountDownLatch(6);
        var counts = new java.util.concurrent.CopyOnWriteArrayList<Integer>();
        var server = ServerBuilder.forPort(0).addService(new CloudDriveFileSrvGrpc.CloudDriveFileSrvImplBase() {
            @Override public void renameFiles(RenameFilesRequest request, StreamObserver<FileOperationResult> response) {
                counts.add(request.getRenameFilesCount()); entered.countDown();
                try { assertThat(entered.await(2, java.util.concurrent.TimeUnit.SECONDS)).isTrue(); }
                catch (InterruptedException exception) { Thread.currentThread().interrupt(); }
                response.onNext(FileOperationResult.newBuilder().setSuccess(true).build()); response.onCompleted();
            }
        }).build().start();
        var properties = new CloudDrive2Properties(); properties.setOrganizationEnabled(true);
        properties.setHost("127.0.0.1"); properties.setPort(server.getPort()); properties.setApiToken("test");
        var client = new CloudDrive2GrpcClient(properties);
        try {
            client.rename(IntStream.rangeClosed(1, 11).mapToObj(i ->
                    new CloudDrive2RenameOperation("/source/" + i + ".mkv", "new-" + i + ".mkv")).toList());
            assertThat(counts).containsExactlyInAnyOrder(1, 2, 2, 2, 2, 2);
        } finally { client.close(); server.shutdownNow(); }
    }

    @Test void keepsDependentRenamesInOriginalOrder() throws Exception {
        var paths = new java.util.concurrent.CopyOnWriteArrayList<String>();
        var active = new java.util.concurrent.atomic.AtomicInteger();
        var max = new java.util.concurrent.atomic.AtomicInteger();
        var server = ServerBuilder.forPort(0).addService(new CloudDriveFileSrvGrpc.CloudDriveFileSrvImplBase() {
            @Override public void renameFiles(RenameFilesRequest request, StreamObserver<FileOperationResult> response) {
                max.accumulateAndGet(active.incrementAndGet(), Math::max);
                request.getRenameFilesList().forEach(row -> paths.add(row.getTheFilePath()));
                active.decrementAndGet();
                response.onNext(FileOperationResult.newBuilder().setSuccess(true).build()); response.onCompleted();
            }
        }).build().start();
        var properties = new CloudDrive2Properties(); properties.setOrganizationEnabled(true);
        properties.setHost("127.0.0.1"); properties.setPort(server.getPort()); properties.setApiToken("test");
        var client = new CloudDrive2GrpcClient(properties);
        try {
            var operations = new ArrayList<CloudDrive2RenameOperation>();
            operations.add(new CloudDrive2RenameOperation("/source/a.mkv", "b.mkv"));
            operations.add(new CloudDrive2RenameOperation("/source/b.mkv", "c.mkv"));
            IntStream.rangeClosed(3, 21).forEach(i -> operations.add(new CloudDrive2RenameOperation("/source/"+i+".mkv", "new-"+i+".mkv")));
            client.rename(operations);
            assertThat(paths).containsExactlyElementsOf(operations.stream().map(CloudDrive2RenameOperation::sourcePath).toList());
            assertThat(max.get()).isEqualTo(1);
        } finally { client.close(); server.shutdownNow(); }
    }

    @Test void drainsAcceptedRequestWhenSecondSubmissionIsRejected() throws Exception {
        var entered = new java.util.concurrent.CountDownLatch(1);
        var rejected = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        var server = ServerBuilder.forPort(0).addService(new CloudDriveFileSrvGrpc.CloudDriveFileSrvImplBase() {
            @Override public void moveFile(MoveFileRequest request, StreamObserver<FileOperationResult> response) {
                entered.countDown();
                try { release.await(5, java.util.concurrent.TimeUnit.SECONDS); }
                catch (InterruptedException exception) { Thread.currentThread().interrupt(); }
                response.onNext(FileOperationResult.newBuilder().setSuccess(true).build()); response.onCompleted();
            }
        }).build().start();
        var properties = new CloudDrive2Properties(); properties.setOrganizationEnabled(true);
        properties.setHost("127.0.0.1"); properties.setPort(server.getPort()); properties.setApiToken("test");
        var client = new CloudDrive2GrpcClient(properties);
        var requests = new java.util.concurrent.ThreadPoolExecutor(1, 1, 0, java.util.concurrent.TimeUnit.SECONDS,
                new java.util.concurrent.LinkedBlockingQueue<Runnable>()) {
            int accepted;
            @Override public void execute(Runnable command) {
                if (accepted++ == 1) {
                    rejected.countDown(); throw new java.util.concurrent.RejectedExecutionException("closing");
                }
                super.execute(command);
            }
        };
        ((java.util.concurrent.ExecutorService) org.springframework.test.util.ReflectionTestUtils
                .getField(client, "fileMutationRequests")).shutdown();
        org.springframework.test.util.ReflectionTestUtils.setField(client, "fileMutationRequests", requests);
        var executor = java.util.concurrent.Executors.newSingleThreadExecutor();
        try {
            var call = executor.submit(() -> client.move(List.of("/source/a.mkv", "/source/b.mkv"), "/target"));
            assertThat(entered.await(2, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            assertThat(rejected.await(2, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            assertThatThrownBy(() -> call.get(100, java.util.concurrent.TimeUnit.MILLISECONDS))
                    .isInstanceOf(java.util.concurrent.TimeoutException.class);
            release.countDown();
            assertThatThrownBy(() -> call.get(2, java.util.concurrent.TimeUnit.SECONDS))
                    .hasCauseInstanceOf(java.util.concurrent.RejectedExecutionException.class);
        } finally { release.countDown(); executor.shutdownNow(); client.close(); server.shutdownNow(); }
    }
}
