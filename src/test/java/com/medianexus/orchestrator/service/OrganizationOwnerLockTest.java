package com.medianexus.orchestrator.service;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class OrganizationOwnerLockTest {
    private static OrganizationOwnerLock held;

    public static void main(String[] args) throws Exception {
        held = OrganizationOwnerLock.acquire(Path.of(args[0]));
        System.out.println("ready");
        System.in.read();
    }

    @Test void onlyReleasedExistingLockProvesExit(@org.junit.jupiter.api.io.TempDir Path directory) throws Exception {
        var process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", System.getProperty("java.class.path"), getClass().getName(), directory.toString()).start();
        String token;
        try {
            assertThat(process.inputReader().readLine()).isEqualTo("ready");
            try (var files = Files.list(directory)) {
                token = files.findFirst().orElseThrow().getFileName().toString();
            }
            assertThat(OrganizationOwnerLock.exited(directory, token)).isFalse();
        } finally {
            process.destroyForcibly().waitFor();
        }
        assertThat(OrganizationOwnerLock.exited(directory, token)).isTrue();
        Files.delete(directory.resolve(token));
        assertThat(OrganizationOwnerLock.exited(directory, token)).isFalse();
    }
}
