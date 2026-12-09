package com.nexusdb.server;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.nexusdb.core.hashing.Sha256;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.filter.OncePerRequestFilter;

final class RateLimitFilter extends OncePerRequestFilter {
    private final RequestLimits limits;
    private final ObjectMapper json;

    RateLimitFilter(RequestLimits limits, ObjectMapper json) {
        this.limits = limits;
        this.json = json;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws IOException, ServletException {
        String path = request.getServletPath().isEmpty() ? request.getRequestURI() : request.getServletPath();
        boolean authentication = "POST".equals(request.getMethod())
                && (path.equals("/api/v1/auth/login") || path.equals("/api/v1/auth/register"));
        String key;
        if (authentication) {
            key = Sha256.hash(request.getRemoteAddr().getBytes(StandardCharsets.UTF_8));
        } else if (path.startsWith("/api/v1/objects")
                && SecurityContextHolder.getContext().getAuthentication() instanceof JwtAuthenticationToken user) {
            key = user.getToken().getSubject();
        } else {
            chain.doFilter(request, response);
            return;
        }
        var decision = limits.allow(key, authentication);
        if (decision.status() == null) {
            chain.doFilter(request, response);
            return;
        }
        response.setStatus(decision.status().value());
        response.setHeader(HttpHeaders.RETRY_AFTER, Long.toString(decision.retryAfter()));
        response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        String detail = decision.status() == HttpStatus.TOO_MANY_REQUESTS
                ? "Request rate exceeded" : "Authentication is temporarily unavailable";
        json.writeValue(response.getOutputStream(), ApiProblems.problem(decision.status(), detail, request));
    }
}
