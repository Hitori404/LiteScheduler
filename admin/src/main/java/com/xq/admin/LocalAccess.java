package com.xq.admin;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.Set;

@Component
class LocalAccess extends OncePerRequestFilter {
    private static final Set<String> hosts = Set.of("127.0.0.1:8090", "localhost:8090");
    private static final Set<String> origins = Set.of("http://127.0.0.1:8090", "http://localhost:8090",
            "http://127.0.0.1:5173", "http://localhost:5173");

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String host = request.getHeader("Host");
        String origin = request.getHeader("Origin");
        response.setHeader("X-Frame-Options", "DENY");
        response.setHeader("X-Content-Type-Options", "nosniff");
        response.setHeader("Cache-Control", "no-store");
        if (host == null || !hosts.contains(host) || origin != null && !origins.contains(origin)
                || "cross-site".equals(request.getHeader("Sec-Fetch-Site"))) {
            response.sendError(403);
            return;
        }
        chain.doFilter(request, response);
    }
}
