package com.mcit.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import org.springframework.web.filter.OncePerRequestFilter;

final class SessionCsrfFilter extends OncePerRequestFilter {
    private static final Set<String> SAFE = Set.of("GET", "HEAD", "OPTIONS");
    private final String browserOrigin;

    SessionCsrfFilter(SessionPolicy policy) {
        this.browserOrigin = policy.browserOrigin();
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        if (request.getServletPath().startsWith("/api/") && !SAFE.contains(request.getMethod())
                && (!Collections.list(request.getHeaders("Origin")).equals(List.of(browserOrigin))
                || !Collections.list(request.getHeaders("X-LawMIS-Request")).equals(List.of("1")))) {
            response.setStatus(HttpServletResponse.SC_FORBIDDEN);
            return;
        }
        chain.doFilter(request, response);
    }
}
