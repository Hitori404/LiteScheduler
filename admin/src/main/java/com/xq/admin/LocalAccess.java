package com.xq.admin;

import com.xq.admin.common.TraceContext;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.Set;

/** 仅允许本机可信来源访问管理操作和只读监控。 */
@Component
class LocalAccess extends OncePerRequestFilter {
    private static final Set<String> HOSTS = Set.of("127.0.0.1:8090", "localhost:8090");
    private static final Set<String> ORIGINS = Set.of("http://127.0.0.1:8090", "http://localhost:8090",
            "http://127.0.0.1:5173", "http://localhost:5173");

    /** 拒绝非本机来源的访问，仅为通过检查的请求建立日志上下文。 */
    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String host = request.getHeader("Host");
        String origin = request.getHeader("Origin");
        response.setHeader("X-Frame-Options", "DENY");
        response.setHeader("X-Content-Type-Options", "nosniff");
        response.setHeader("Cache-Control", "no-store");
        if (host == null || !HOSTS.contains(host) || origin != null && !ORIGINS.contains(origin)
                || "cross-site".equals(request.getHeader("Sec-Fetch-Site"))) {
            response.sendError(403);
            return;
        }
        try (TraceContext scope = TraceContext.open()) {
            chain.doFilter(request, response);
        }
    }
}
