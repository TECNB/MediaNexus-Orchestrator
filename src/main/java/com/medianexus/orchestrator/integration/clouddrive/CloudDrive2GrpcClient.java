package com.medianexus.orchestrator.integration.clouddrive;

import static com.medianexus.orchestrator.service.organization.LibraryOrganizationPlan.join;
import static com.medianexus.orchestrator.service.organization.LibraryOrganizationPlan.normalizePath;
import static com.medianexus.orchestrator.service.organization.LibraryOrganizationPlan.parentPath;
import static com.medianexus.orchestrator.service.organization.LibraryOrganizationPlan.fileName;

import com.medianexus.orchestrator.config.CloudDrive2Properties;
import com.medianexus.orchestrator.integration.clouddrive.proto.CloudDriveFileSrvGrpc;
import com.medianexus.orchestrator.integration.clouddrive.proto.CloudDriveFileSrvGrpc.CloudDriveFileSrvBlockingStub;
import com.medianexus.orchestrator.integration.clouddrive.proto.CreateFolderRequest;
import com.medianexus.orchestrator.integration.clouddrive.proto.FileOperationResult;
import com.medianexus.orchestrator.integration.clouddrive.proto.ListSubFileRequest;
import com.medianexus.orchestrator.integration.clouddrive.proto.MoveFileRequest;
import com.medianexus.orchestrator.integration.clouddrive.proto.MultiFileRequest;
import com.medianexus.orchestrator.integration.clouddrive.proto.RenameFileRequest;
import com.medianexus.orchestrator.integration.clouddrive.proto.RenameFilesRequest;
import com.medianexus.orchestrator.integration.clouddrive.proto.SubFilesReply;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.Metadata;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.MetadataUtils;
import jakarta.annotation.PreDestroy;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

@Component
class CloudDrive2GrpcClient implements CloudDrive2FileOperations {
    private static final Logger log = LoggerFactory.getLogger(CloudDrive2GrpcClient.class);
    private static final int MAX_MUTATION_REQUESTS = 6;
    static final int MAX_MUTATION_ITEMS = 10;
    static final int MUTATION_WAVE_SIZE = MAX_MUTATION_ITEMS * MAX_MUTATION_REQUESTS;

    private static final Metadata.Key<String> AUTHORIZATION =
            Metadata.Key.of("Authorization", Metadata.ASCII_STRING_MARSHALLER);

    private final CloudDrive2Properties properties;
    private final ManagedChannel channel;
    private final CloudDriveFileSrvBlockingStub blockingStub;
    private final ExecutorService fileMutationRequests = Executors.newFixedThreadPool(MAX_MUTATION_REQUESTS);

    CloudDrive2GrpcClient(CloudDrive2Properties properties) {
        this.properties = properties;
        if (!properties.isOrganizationEnabled()) {
            this.channel = null;
            this.blockingStub = null;
            return;
        }
        validateConfiguration(properties);
        this.channel = ManagedChannelBuilder.forAddress(properties.getHost().trim(), properties.getPort())
                .usePlaintext()
                .build();
        Metadata metadata = new Metadata();
        metadata.put(AUTHORIZATION, bearerToken(properties.getApiToken()));
        this.blockingStub = CloudDriveFileSrvGrpc.newBlockingStub(channel)
                .withInterceptors(MetadataUtils.newAttachHeadersInterceptor(metadata));
    }

    // 只用列表已有的 PikPakSha1。不同算法不能互认，也不请求 CD2 计算摘要。
    private static String hash(com.medianexus.orchestrator.integration.clouddrive.proto.CloudDriveFile file) {
        String value = file.getFileHashesOrDefault(3, "");
        return value.matches("(?i)[0-9a-f]{40}") ? value.toLowerCase(Locale.ROOT) : null;
    }

    private static String stamp(com.medianexus.orchestrator.integration.clouddrive.proto.CloudDriveFile file) {
        if (file.getId().isBlank()) return "";
        // 目录的修改时间随子项变动。只有文件使用最后修改时间识别路径复用。
        String modified = file.getIsDirectory() ? "" : file.getWriteTime().getSeconds() + ":" + file.getWriteTime().getNanos();
        String value = file.getFullPathName() + "\n" + file.getId() + "\n" + file.getCreateTime().getSeconds()
                + ":" + file.getCreateTime().getNanos() + "\n" + modified + "\n" + hash(file);
        return "cd2:" + java.util.UUID.nameUUIDFromBytes(value.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    @Override
    public List<CloudDrive2FileEntry> list(String path, boolean forceRefresh) {
        ListSubFileRequest request = ListSubFileRequest.newBuilder()
                .setPath(path)
                .setForceRefresh(forceRefresh)
                .build();
        var reader = stub(); // Reuse one deadline across all read attempts.
        for (int attempt = 1; ; attempt++) {
            try {
                Iterator<SubFilesReply> replies = reader.getSubFiles(request);
                List<CloudDrive2FileEntry> files = new ArrayList<>();
                while (replies.hasNext()) {
                    replies.next().getSubFilesList().forEach(file -> files.add(new CloudDrive2FileEntry(
                            file.getName(), file.getFullPathName(), file.getSize(), file.getIsDirectory(), file.getId(), hash(file), stamp(file))));
                }
                return files;
            } catch (StatusRuntimeException exception) {
                String description = exception.getStatus().getDescription();
                boolean transientDavList = (exception.getStatus().getCode() == io.grpc.Status.Code.INTERNAL
                        || exception.getStatus().getCode() == io.grpc.Status.Code.UNKNOWN)
                        && description != null && description.contains("list response code not 207");
                long remainingMs = reader.getCallOptions().getDeadline().timeRemaining(TimeUnit.MILLISECONDS);
                if (!transientDavList || attempt >= 5 || remainingMs <= 100)
                    throw grpcFailure("CloudDrive2 list failed [" + exception.getStatus().getCode() + "]: " + path, exception);
                long backoffMs = Math.min(500L << (attempt - 1), 3000L);
                try { Thread.sleep(Math.min(backoffMs, Math.max(1L, remainingMs - 100L))); }
                catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new CloudDrive2ClientException("CloudDrive2 list interrupted", io.grpc.Status.Code.CANCELLED, interrupted);
                }
            }
        }
    }

    @Override
    public void createFolder(String parentPath, String folderName) {
        var request = CreateFolderRequest.newBuilder().setParentPath(parentPath).setFolderName(folderName).build();
        executeMutation("createFolder", 1, request, (client, folder) -> client.createFolder(folder).getResult());
    }

    @Override
    public void rename(List<CloudDrive2RenameOperation> operations) {
        if (operations.isEmpty()) {
            return;
        }
        List<String> sources = operations.stream().map(CloudDrive2RenameOperation::sourcePath).toList();
        List<String> targets = operations.stream()
                .map(operation -> join(parentPath(operation.sourcePath()), operation.targetName())).toList();
        int requestWidth = independentRenames(sources, targets) ? MAX_MUTATION_REQUESTS : 1;
        executeMutationBatches(operations, requestWidth, MAX_MUTATION_ITEMS, batch -> {
            RenameFilesRequest.Builder request = RenameFilesRequest.newBuilder();
            batch.forEach(operation -> request.addRenameFiles(RenameFileRequest.newBuilder()
                    .setTheFilePath(operation.sourcePath()).setNewName(operation.targetName()).build()));
            executeMutation("rename", batch.size(), request.build(), CloudDriveFileSrvBlockingStub::renameFiles);
        });
    }

    @Override
    public void move(List<String> sourcePaths, String targetDirectory) {
        if (sourcePaths.isEmpty()) {
            return;
        }
        Set<String> targetNames = new HashSet<>();
        boolean independent = independentPaths(sourcePaths) && sourcePaths.stream()
                .map(CloudDrive2GrpcClient::canonicalPath).map(path -> parentPath(path)).distinct().count() == 1
                && sourcePaths.stream().allMatch(path -> targetNames.add(fileName(path).toLowerCase(Locale.ROOT)));
        executeMutationBatches(sourcePaths, independent ? MAX_MUTATION_REQUESTS : 1, MAX_MUTATION_ITEMS, batch -> {
            MoveFileRequest request = MoveFileRequest.newBuilder().addAllTheFilePaths(batch)
                    .setDestPath(targetDirectory).setConflictPolicy(MoveFileRequest.ConflictPolicy.Skip).build();
            moveRequest(request);
        });
    }

    /** 一个整理断点只对应一次 Skip 请求，不经过通用移动的并行拆分。 */
    @Override
    public void moveStagedBatch(List<String> sources, String destination) {
        if (sources.isEmpty() || sources.size() > MAX_MUTATION_ITEMS)
            throw new IllegalArgumentException("整理移动批次必须包含 1 至 10 个文件");
        var request = MoveFileRequest.newBuilder().addAllTheFilePaths(sources).setDestPath(destination)
                .setConflictPolicy(MoveFileRequest.ConflictPolicy.Skip).build();
        var response = new MoveResponse();
        try {
            executeMutation("move", sources.size(), request, (stub, batch) ->
                    io.grpc.stub.ClientCalls.blockingUnaryCall(stub.getChannel(), CloudDriveFileSrvGrpc.getMoveFileMethod(),
                            stub.getCallOptions().withStreamTracerFactory(response), batch));
        } catch (CloudDrive2MoveFailure failure) {
            if (response.received) failure.serverResponded();
            throw failure;
        }
    }

    // 本地连接异常也可能映射成 INTERNAL。只有收到服务端 trailers 才有远端返回证据。
    private static final class MoveResponse extends io.grpc.ClientStreamTracer.Factory {
        private volatile boolean received;

        @Override public io.grpc.ClientStreamTracer newClientStreamTracer(io.grpc.ClientStreamTracer.StreamInfo info, Metadata headers) {
            return new io.grpc.ClientStreamTracer() {
                @Override public void inboundTrailers(Metadata trailers) { received = true; }
            };
        }
    }

    @Override
    public List<String> moveKeepingBoth(String sourcePath, String targetDirectory) {
        MoveFileRequest request = MoveFileRequest.newBuilder()
                .addTheFilePaths(sourcePath)
                .setDestPath(targetDirectory)
                .setConflictPolicy(MoveFileRequest.ConflictPolicy.Rename)
                .build();
        return moveRequest(request).getResultFilePathsList();
    }

    private FileOperationResult moveRequest(MoveFileRequest request) {
        return executeMutation("move", request.getTheFilePathsCount(), request, CloudDriveFileSrvBlockingStub::moveFile);
    }

    @Override
    public void delete(List<String> paths) {
        if (paths.isEmpty()) return;
        var request = MultiFileRequest.newBuilder().addAllPath(paths).build();
        executeMutation("delete", paths.size(), request, CloudDriveFileSrvBlockingStub::deleteFiles);
    }

    /** 每个物理写请求只提交一次。回执仅证明 CD2 受理，文件是否落位仍由调用方核对。 */
    private <T> FileOperationResult executeMutation(String operation, int count, T request,
            BiFunction<CloudDriveFileSrvBlockingStub, T, FileOperationResult> write) {
        long started = System.nanoTime();
        String outcome = "FAILED";
        try {
            FileOperationResult reply = write.apply(stub(), request);
            if (!reply.getSuccess()) {
                outcome = "REJECTED";
                if (request instanceof MoveFileRequest)
                    throw CloudDrive2MoveFailure.recordFailure(null, reply.getErrorMessage(), count, started);
                throw new CloudDrive2ClientException("CloudDrive2 " + operation + " rejected");
            }
            outcome = "ACCEPTED";
            return reply;
        } catch (StatusRuntimeException exception) {
            var status = exception.getStatus();
            outcome = status.getCode().name();
            if (request instanceof MoveFileRequest)
                throw CloudDrive2MoveFailure.recordFailure(exception, status.getDescription(), count, started);
            throw new CloudDrive2ClientException("CloudDrive2 " + operation + " failed [" + outcome + "]",
                    status.getCode(), exception);
        } finally {
            log.info("CD2 batch operation={} count={} elapsedMs={} result={}", operation, count,
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started), outcome);
        }
    }

    private <T> void executeMutationBatches(List<T> operations, int requestWidth, int batchSize, Consumer<List<T>> submit) {
        int waveSize = batchSize * requestWidth;
        for (int offset = 0; offset < operations.size(); offset += waveSize) {
            int end = Math.min(offset + waveSize, operations.size());
            int groups = Math.min(requestWidth, end - offset);
            if (requestWidth == 1 || end - offset == 1) {
                submit.accept(operations.subList(offset, end));
                continue;
            }
            List<CompletableFuture<Void>> pending = new ArrayList<>();
            RuntimeException submissionFailure = null;
            try {
                for (int group = 0; group < groups; group++) {
                    int start = offset + group * (end - offset) / groups;
                    int stop = offset + (group + 1) * (end - offset) / groups;
                    List<T> batch = operations.subList(start, stop);
                    pending.add(CompletableFuture.runAsync(() -> submit.accept(batch), fileMutationRequests));
                }
            } catch (RuntimeException exception) {
                submissionFailure = exception;
            }
            // 失败或调用线程中断都不取消已发写请求；全部结清后才能释放整理认领。
            try {
                CompletableFuture.allOf(pending.toArray(CompletableFuture[]::new)).join();
            } catch (CompletionException exception) {
                if (submissionFailure != null) {
                    submissionFailure.addSuppressed(exception);
                    throw submissionFailure;
                }
                if (exception.getCause() instanceof RuntimeException failure) throw failure;
                throw exception;
            }
            if (submissionFailure != null) throw submissionFailure;
        }
    }

    private boolean independentRenames(List<String> sources, List<String> targets) {
        if (!independentPaths(sources) || !independentPaths(targets)) return false;
        for (String source : sources) {
            for (String target : targets) {
                if (overlappingPaths(canonicalPath(source), canonicalPath(target))) return false;
            }
        }
        return true;
    }

    private boolean independentPaths(List<String> paths) {
        List<String> canonical = paths.stream().map(CloudDrive2GrpcClient::canonicalPath).toList();
        for (int i = 0; i < canonical.size(); i++) {
            for (int j = i + 1; j < canonical.size(); j++) {
                if (overlappingPaths(canonical.get(i), canonical.get(j))) return false;
            }
        }
        return true;
    }

    private static String canonicalPath(String path) {
        return normalizePath(path).toLowerCase(Locale.ROOT);
    }

    private static boolean overlappingPaths(String first, String second) {
        return first.equals(second) || first.startsWith(second + "/") || second.startsWith(first + "/");
    }

    private CloudDriveFileSrvBlockingStub stub() {
        if (!properties.isOrganizationEnabled()) {
            throw new CloudDrive2ClientException("CloudDrive2 媒体整理已停用");
        }
        Duration timeout = properties.getOperationTimeout();
        return blockingStub.withDeadlineAfter(timeout.toMillis(), TimeUnit.MILLISECONDS);
    }

    private CloudDrive2ClientException grpcFailure(String message, StatusRuntimeException exception) {
        return new CloudDrive2ClientException(message + ": " + exception.getStatus().getDescription(),
                exception.getStatus().getCode(), exception);
    }

    private static void validateConfiguration(CloudDrive2Properties properties) {
        if (!StringUtils.hasText(properties.getHost())) {
            throw new IllegalStateException("MEDIANEXUS_CLOUDDRIVE2_HOST must be configured when CD2 organization is enabled");
        }
        if (!StringUtils.hasText(properties.getApiToken())) {
            throw new IllegalStateException("MEDIANEXUS_CLOUDDRIVE2_API_TOKEN must be configured when CD2 organization is enabled");
        }
    }

    private static String bearerToken(String apiToken) {
        String normalized = apiToken.trim();
        return normalized.regionMatches(true, 0, "Bearer ", 0, "Bearer ".length())
                ? normalized
                : "Bearer " + normalized;
    }

    @PreDestroy
    void close() {
        fileMutationRequests.shutdown();
        if (channel == null) return;
        channel.shutdown();
        try {
            if (!channel.awaitTermination(5, TimeUnit.SECONDS)) {
                channel.shutdownNow();
            }
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            channel.shutdownNow();
        }
    }
}
