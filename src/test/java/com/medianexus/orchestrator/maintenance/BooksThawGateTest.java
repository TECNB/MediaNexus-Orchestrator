package com.medianexus.orchestrator.maintenance;

import com.medianexus.orchestrator.common.exception.BusinessException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.handler.MappedInterceptor;
import org.springframework.web.util.ServletRequestPathUtils;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BooksThawGateTest {
    @Test
    void blocksAllThreeTaskWritesUntilRelease(@TempDir Path directory) throws Exception {
        var registry = new InterceptorRegistry() {
            MappedInterceptor gate() { return (MappedInterceptor) getInterceptors().get(0); }
        };
        Path marker = directory.resolve("gate");
        BooksThawGate.register(registry, marker);
        for (String suffix : new String[]{"", "/id/items/1/resume", "/id/redownload"}) {
            var request = new MockHttpServletRequest("POST", "/api/v1/books/tasks" + suffix);
            ServletRequestPathUtils.parseAndCache(request);
            assertTrue(registry.gate().matches(request));
            assertThrows(BusinessException.class, () -> registry.gate().preHandle(request, null, this));
        }
        Files.move(directory.resolve("gate.waiting"), marker);
        assertTrue(registry.gate().preHandle(new MockHttpServletRequest("POST", "/api/v1/books/tasks"), null, this));
    }

    @Test
    void onlyAtomicReleaseOpensTaskRoutes(@TempDir Path directory) throws IOException {
        Path waiting = Files.createFile(directory.resolve("waiting"));
        Path released = directory.resolve("released");
        assertThrows(BusinessException.class, () -> BooksThawGate.allowed(released, "POST"));
        Files.createSymbolicLink(released, waiting);
        assertThrows(BusinessException.class, () -> BooksThawGate.allowed(released, "POST"));
        Files.delete(released);
        Files.move(waiting, released);
        assertTrue(BooksThawGate.allowed(released, "POST"));
    }
}
