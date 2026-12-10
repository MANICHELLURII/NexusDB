package com.nexusdb.server;

import com.nexusdb.operations.RequestTracing;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
class RequestTraceFilter extends OncePerRequestFilter {
    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return request.getRequestURI().startsWith("/actuator/");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String path = request.getRequestURI();
        String operation = path.endsWith("/content") ? "download"
                : path.endsWith("/versions") && request.getMethod().equals("POST") ? "upload"
                : path.startsWith("/api/v1/auth/") ? "authentication"
                : path.startsWith("/internal/admin/") ? "administration" : "api";
        try (var scope = RequestTracing.ingress(operation)) {
            response.setHeader("X-Request-ID", scope.traceId());
            chain.doFilter(request, response);
            scope.status(response.getStatus());
        }
    }
}
