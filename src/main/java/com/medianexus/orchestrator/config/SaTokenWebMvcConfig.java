package com.medianexus.orchestrator.config;

import com.medianexus.orchestrator.service.AuthService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

@Configuration
public class SaTokenWebMvcConfig implements WebMvcConfigurer {

    private final AuthService authService;

    public SaTokenWebMvcConfig(AuthService authService) {
        this.authService = authService;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(new HandlerInterceptor() {
                    @Override
                    public boolean preHandle(
                            HttpServletRequest request,
                            HttpServletResponse response,
                            Object handler
                    ) {
                        if ("OPTIONS".equalsIgnoreCase(request.getMethod())) {
                            return true;
                        }
                        String path = request.getRequestURI();
                        if (("POST".equals(request.getMethod()) && path.equals("/api/v1/integrations/autobangumi/releases"))
                                || ("GET".equals(request.getMethod()) && (path.matches("/api/v1/integrations/autobangumi/releases/[0-9a-fA-F-]{36}")
                                || path.matches("/api/v1/integrations/autobangumi/rules/[1-9][0-9]{0,8}")))) return true;
                        if (path.startsWith("/api/v1/books/")) {
                            authService.requireAdminUser();
                        } else {
                            authService.requireCurrentUser();
                        }
                        return true;
                    }
                })
                .addPathPatterns("/api/**")
                .excludePathPatterns(
                        "/api/v1/auth/register",
                        "/api/v1/auth/login",
                        "/api/v1/emby/webhooks/playback",
                        "/api/v1/emby/webhooks/library",
                        "/api/v1/wecom/ingest/callback",
                        "/api/v1/health"
                );
    }
}
