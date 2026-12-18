package com.medianexus.orchestrator.service;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.UUID;

/** 每个 JVM 独占一个随机文件直到进程退出。只有看到同一文件且可加锁才证明旧执行者已退出。 */
final class OrganizationOwnerLock {
    private static final Path DIRECTORY = Path.of("/app/logs/organization-owners");
    private static final OrganizationOwnerLock CURRENT = acquire(DIRECTORY);
    private final String token;
    private final FileLock lifetime;

    private OrganizationOwnerLock(String token, FileLock lifetime) {
        this.token = token;
        this.lifetime = lifetime;
    }

    static String current() {
        return CURRENT == null ? null : CURRENT.token;
    }

    static OrganizationOwnerLock acquire(Path directory) {
        String token = "lock-" + UUID.randomUUID();
        try {
            Files.createDirectories(directory);
            var channel = FileChannel.open(directory.resolve(token), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
            try {
                return new OrganizationOwnerLock(token, channel.lock());
            } catch (IOException | RuntimeException failure) {
                channel.close();
                throw failure;
            }
        } catch (IOException | SecurityException unavailable) {
            return null;
        }
    }

    static boolean exited(String token) {
        return !token.equals(current()) && exited(DIRECTORY, token);
    }

    static boolean exited(Path directory, String token) {
        if (!token.matches("lock-[a-f0-9-]{36}")) return false;
        // 不创建缺失文件。跨主机、目录未挂载和旧凭据丢失都不能证明退出。
        try (var channel = FileChannel.open(directory.resolve(token), StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
             var lock = channel.tryLock()) {
            return lock != null;
        } catch (IOException | SecurityException | java.nio.channels.OverlappingFileLockException uncertain) {
            return false;
        }
    }
}
