package com.medianexus.orchestrator.maintenance;

import com.medianexus.orchestrator.common.exception.BusinessException;
import com.medianexus.orchestrator.common.exception.ErrorCode;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;

@Component
public final class BooksThawGate implements WebMvcConfigurer {
    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        String generation = System.getenv("BOOKS_KXO_THAW");
        if (generation == null) return;
        if (!generation.matches("[0-9a-f]{64}")) throw new IllegalStateException("Invalid maintenance generation");
        Path marker = Path.of("/tmp", "books-thaw-" + generation);
        register(registry, marker);
    }

    static void register(InterceptorRegistry registry, Path marker) {
        registry.addInterceptor(new HandlerInterceptor() {
            @Override
            public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
                return allowed(marker, request.getMethod());
            }
        }).addPathPatterns("/api/v1/books/tasks", "/api/v1/books/tasks/**", "/api/v1/books/manual-manga");
        try {
            Files.createFile(marker.resolveSibling(marker.getFileName() + ".waiting"),
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        } catch (IOException failure) {
            throw new IllegalStateException("Unverified maintenance gate", failure);
        }
    }

    static boolean allowed(Path marker, String method) {
        if ("OPTIONS".equals(method) || Files.isRegularFile(marker, LinkOption.NOFOLLOW_LINKS)) return true;
        throw new BusinessException(ErrorCode.CONFLICT, "书库维护中，请稍后核对任务状态", HttpStatus.CONFLICT);
    }
}
