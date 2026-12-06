package com.medianexus.orchestrator.integration.pikpak;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.medianexus.orchestrator.config.PikPakPatProperties;
import com.medianexus.orchestrator.integration.openlist.OpenListClientException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
final class PikPakLocalUpload {
    record Uploaded(String id, Path attempt, Path pending) { }
    record UploadReference(String id, Path attempt) { }
    private final PikPakPatProperties properties;
    private final ObjectMapper json;
    PikPakLocalUpload(PikPakPatProperties properties, ObjectMapper json) {
        this.properties = properties;
        this.json = json;
    }

    Uploaded upload(Path local, String parent, String name, String accountId, String token) {
        try {
            if (properties.getUploadExecutable() == null || !Files.isExecutable(Path.of(properties.getUploadExecutable()))
                    || properties.getUploadStateDirectory() == null || properties.getUploadTimeout() == null
                    || properties.getUploadTimeout().isNegative() || properties.getUploadTimeout().isZero())
                throw failure("PAT 官方上传程序或状态目录未配置");
            String hash = sha256(local);
            String intent = digest(accountId + "\n" + parent + "\n" + name);
            Path state = Path.of(properties.getUploadStateDirectory()).resolve(intent);
            Files.createDirectories(state, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
            Path pending = state.resolve("pending");
            String attemptId = UUID.randomUUID().toString();
            try {
                Files.writeString(pending, attemptId, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
            } catch (java.nio.file.FileAlreadyExistsException prior) {
                throw failure("PAT 上传已有发送记录，须核对结果；未重复上传");
            }
            Path attempt = state.resolve(attemptId);
            Files.createDirectory(attempt, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
            Files.writeString(attempt.resolve("intent.json"), json.writeValueAsString(Map.of(
                    "account", accountId, "parent", parent, "name", name, "sha256", hash, "phase", "UPLOAD_SENT")));
            Path output = attempt.resolve("upload.json");
            run(List.of("upload", local.toString(), "-p", parent, "-n", name, "-w", "--parallel", "1",
                    "--checkpoint", attempt.resolve("checkpoint").toString(), "-F", "json"), token, output);
            JsonNode response = json.readTree(Files.readString(output));
            String id = response.path("file_id").asText("");
            if (!id.matches("[A-Za-z0-9_-]{1,256}") || !"PHASE_TYPE_COMPLETE".equals(response.path("phase").asText()))
                throw failure("PAT 上传响应未确认完成，结果记录已保留");
            Files.writeString(attempt.resolve("file-id"), id, StandardOpenOption.CREATE_NEW);
            Path readback = attempt.resolve("readback");
            run(List.of("download", id, "-o", readback.toString()), token, attempt.resolve("download.log"));
            if (!hash.equals(sha256(readback))) throw failure("PAT 上传内容读回不一致，文件保留待核对");
            Files.delete(readback);
            return new Uploaded(id, attempt, pending);
        } catch (IOException e) {
            throw failure("PAT 上传或读回结果未知，未自动重试");
        }
    }

    void download(String id, Path destination, String token) {
        try { run(List.of("download", id, "-o", destination.toString()), token, destination.resolveSibling(destination.getFileName() + ".log")); }
        catch (IOException failure) { throw failure("PAT 原字幕读取失败，未替换"); }
    }

    void backupPrevious(Uploaded uploaded, String id, long bytes, String token) {
        if (bytes <= 0 || bytes > 64L * 1024 * 1024) throw failure("PAT 原字幕大小不可核验，未替换");
        Path backup = uploaded.attempt().resolve("old-subtitle");
        download(id, backup, token);
        try {
            if (Files.size(backup) != bytes) throw failure("PAT 原字幕读取大小不符，未替换");
            Files.writeString(uploaded.attempt().resolve("old-content.json"), json.writeValueAsString(
                    Map.of("oldId", id, "bytes", bytes, "sha256", sha256(backup))), StandardOpenOption.CREATE_NEW);
        } catch (IOException failure) { throw failure("PAT 原字幕内容检查点未保存，未替换"); }
    }

    void checkpoint(Uploaded upload, Object state) {
        try {
            Path temp = upload.attempt().resolve("replacement.tmp");
            Files.writeString(temp, json.writeValueAsString(state));
            Files.move(temp, upload.attempt().resolve("replacement.json"), java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) { throw failure("PAT 覆盖检查点未保存，停止后续写入"); }
    }

    void complete(Uploaded upload) {
        try {
            Files.writeString(upload.attempt().resolve("complete"), "COMPLETE", StandardOpenOption.CREATE_NEW);
            Files.delete(upload.pending());
        } catch (IOException e) { throw failure("PAT 上传已核实但完成记录未确认，须核对后续操作"); }
    }
    void cleanupComplete(UploadReference reference) throws IOException {
        if (!Files.readString(reference.attempt().resolve("file-id")).trim().equals(reference.id()))
            throw new IOException("Upload receipt identity mismatch");
        Files.writeString(reference.attempt().resolve("cleanup-complete"), "COMPLETE");
        Path pending = reference.attempt().getParent().resolve("pending");
        if (Files.exists(pending) && Files.readString(pending).trim().equals(reference.attempt().getFileName().toString()))
            Files.delete(pending);
    }


    private void run(List<String> args, String token, Path output) throws IOException {
        List<String> command = new ArrayList<>();
        command.add(properties.getUploadExecutable());
        command.addAll(args);
        ProcessBuilder builder = new ProcessBuilder(command).redirectOutput(output.toFile())
                .redirectError(output.resolveSibling(output.getFileName() + ".stderr").toFile());
        builder.environment().put("PIKPAK_TOKEN", token);
        Process process = builder.start();
        try {
            if (!process.waitFor(properties.getUploadTimeout().toMillis(), TimeUnit.MILLISECONDS)) {
                process.destroy();
                if (!process.waitFor(2, TimeUnit.SECONDS)) {
                    process.destroyForcibly();
                    process.waitFor(2, TimeUnit.SECONDS);
                }
                throw failure("PAT 上传程序超时，结果未知；未自动重试");
            }
            if (process.exitValue() != 0) throw failure("PAT 上传程序失败，私有结果已保存；未自动重试");
        } catch (InterruptedException e) {
            process.destroyForcibly();
            Thread.currentThread().interrupt();
            throw failure("PAT 上传中断，结果未知；未自动重试");
        }
    }

    static String sha256(Path file) throws IOException {
        try (var input = Files.newInputStream(file)) {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[65536];
            for (int count; (count = input.read(buffer)) != -1;) digest.update(buffer, 0, count);
            return HexFormat.of().formatHex(digest.digest());
        } catch (java.security.NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }

    private static String digest(String value) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(value.getBytes(java.nio.charset.StandardCharsets.UTF_8))); }
        catch (java.security.NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }

    private static OpenListClientException failure(String message) { return new OpenListClientException(message); }
}
