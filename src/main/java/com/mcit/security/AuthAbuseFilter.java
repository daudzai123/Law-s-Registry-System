package com.mcit.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Arrays;
import java.util.Collections;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.web.filter.OncePerRequestFilter;

public final class AuthAbuseFilter extends OncePerRequestFilter {
    private static final Map<String, AuthAbuseGuard.Operation> PATHS = Map.of(
            "/api/auth/authenticate", AuthAbuseGuard.Operation.LOGIN,
            "/api/users/forgot-password", AuthAbuseGuard.Operation.RESET_REQUEST,
            "/api/users/validate-otp-code", AuthAbuseGuard.Operation.OTP,
            "/api/users/reset-password", AuthAbuseGuard.Operation.RESET_COMPLETE);
    private final AuthAbuseGuard guard;
    private final Set<String> trustedProxies;
    public static final String CLIENT_IP = AuthAbuseFilter.class.getName() + ".clientIp";

    AuthAbuseFilter(AuthAbuseGuard guard, String proxies) {
        this.guard = guard;
        trustedProxies = Arrays.stream(proxies.split(",")).map(String::strip).filter(s -> !s.isEmpty())
                .map(value -> {
                    String address = numericAddress(value);
                    if (address == null) throw new IllegalArgumentException("Invalid trusted proxy IP");
                    return address;
                }).collect(Collectors.toUnmodifiableSet());
    }

    String clientAddress(HttpServletRequest request) {
        String peer = numericAddress(request.getRemoteAddr());
        if (peer == null) return "unknown";
        if (trustedProxies.contains(peer)) {
            var forwarded = Collections.list(request.getHeaders("X-Real-IP"));
            if (forwarded.size() == 1) {
                String client = numericAddress(forwarded.get(0).strip());
                if (client != null) return client;
            }
        }
        return peer;
    }

    private static String numericAddress(String value) {
        if (value == null || value.length() > 45) return null;
        if (!value.matches("(?:[0-9]{1,3}\\.){3}[0-9]{1,3}")
                && !(value.contains(":") && value.matches("[0-9a-fA-F:.]+"))) return null;
        try {
            return InetAddress.getByName(value).getHostAddress();
        } catch (UnknownHostException ex) {
            return null;
        }
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String ip = clientAddress(request);
        request.setAttribute(CLIENT_IP, ip);
        var operation = PATHS.get(request.getServletPath());
        if (operation != null && "POST".equals(request.getMethod())) {
            try {
                guard.checkIp(operation, ip);
            } catch (AuthAbuseGuard.Throttled ex) {
                reject(request, response, ex);
                return;
            }
        }
        chain.doFilter(request, response);
    }

    static void reject(HttpServletRequest request, HttpServletResponse response, AuthAbuseGuard.Throttled ex)
            throws IOException {
        response.setStatus(429);
        response.setHeader("Retry-After", Long.toString(ex.retryAfter()));
        response.setHeader("Cache-Control", "no-store");
        response.setContentType("application/json;charset=UTF-8");
        response.getWriter().write("{\"error\":\"" + ex.message(request.getLocale()) + "\"}");
    }
}
