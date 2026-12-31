package com.mcit.security;

import jakarta.servlet.*;
import jakarta.servlet.http.*;
import java.io.IOException;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongSupplier;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

final class ApiAbuseFilter extends OncePerRequestFilter {
    enum Operation {
        SEARCH(600, 120, 8), REPORT(240, 60, 6), ANALYTICS(120, 30, 4),
        EVENT(360, 120, 12), CATALOG(2400, 300, 24), DOWNLOAD(900, 180, 32),
        RANGE(6000, 1800, 48), UPLOAD(120, 24, 4), BACKUP(20, 6, 1),
        ARCHIVE(120, 30, 4), PROGRESS(1200, 240, 32), STREAM(120, 20, 32);

        final Rule defaults;
        Operation(int ip, int account, int concurrent) {
            defaults = new Rule(ip, account, concurrent);
        }
    }

    record Rule(int ip, int account, int concurrent) {
        Rule {
            if (ip < 1 || account < 1 || concurrent < 1)
                throw new IllegalArgumentException("API limits must be positive");
        }
    }

    @ConfigurationProperties("lawmis.api-limits")
    record Policy(@DefaultValue("4096") int keysPerScope, Map<Operation, Rule> rules) {
        Policy {
            if (keysPerScope < 1 || keysPerScope > 100000)
                throw new IllegalArgumentException("Invalid API limiter capacity");
            rules = rules == null ? Map.of() : Map.copyOf(rules);
        }
    }

    private static final long WINDOW = 60_000;
    private final Map<Operation, Gate> gates = new EnumMap<>(Operation.class);
    private final LongSupplier millis;

    ApiAbuseFilter(Policy policy, LongSupplier millis) {
        this.millis = millis;
        for (Operation op : Operation.values())
            gates.put(op, new Gate(policy.rules.getOrDefault(op, op.defaults), policy.keysPerScope));
    }

    private static final class Window {
        final long end;
        int count;
        Window(long now) { end = now + WINDOW; }
    }

    // Insertion order is expiration order. Never evict live counters under pressure.
    private static final class Budget<K> {
        final LinkedHashMap<K, Window> windows = new LinkedHashMap<>();

        Window check(K key, long now, int max, int capacity) {
            var iterator = windows.values().iterator();
            while (iterator.hasNext()) {
                if (iterator.next().end > now) break;
                iterator.remove();
            }
            Window current = windows.get(key);
            if (current == null && windows.size() >= capacity)
                throw retry(windows.values().iterator().next().end - now);
            if (current != null && current.count >= max) throw retry(current.end - now);
            return current;
        }

        void charge(K key, Window current, long now) {
            if (current == null) windows.put(key, current = new Window(now));
            current.count++;
        }
    }

    private static AuthAbuseGuard.Throttled retry(long millis) {
        return new AuthAbuseGuard.Throttled(Math.max(1, (millis + 999) / 1000));
    }

    private final class Gate {
        final Rule rule;
        final int capacity;
        final Budget<String> ips = new Budget<>();
        final Budget<Long> accounts = new Budget<>();
        int active;

        Gate(Rule rule, int capacity) {
            this.rule = rule;
            this.capacity = capacity;
        }

        synchronized void enter(String ip, Long account) {
            long now = millis.getAsLong();
            Window user = account == null ? null : accounts.check(account, now, rule.account, capacity);
            Window address = ips.check(ip, now, rule.ip, capacity);
            if (active >= rule.concurrent) throw retry(1000);
            ips.charge(ip, address, now);
            if (account != null) accounts.charge(account, user, now);
            active++;
        }

        synchronized void leave() { active--; }
    }

    static Operation operation(String method, String path, boolean range) {
        if ("OPTIONS".equals(method)) return null;
        if (path.startsWith("/api/backup/")) {
            if (path.equals("/api/backup/create") || path.startsWith("/api/backup/restore/")
                    || path.startsWith("/api/backup/delete/")) return Operation.BACKUP;
            if (path.startsWith("/api/backup/restore-progress"))
                return path.endsWith("/stream") ? Operation.STREAM : Operation.PROGRESS;
            return Operation.ARCHIVE;
        }
        if (path.equals("/api/public-analytics")) return Operation.ANALYTICS;
        if (path.startsWith("/api/activity-log/")) return Operation.REPORT;
        if (path.equals("/api/auth/register") || path.equals("/api/auth/profile")) return Operation.UPLOAD;
        if (path.equals("/api/users") || path.startsWith("/api/users/search") || path.equals("/api/users/sorted"))
            return Operation.SEARCH;
        if (!path.startsWith("/api/laws")) return null;
        if ("PATCH".equals(method) || "POST".equals(method)) {
            if (path.equals("/api/laws/public/page-view")) return Operation.EVENT;
            if (!path.endsWith("/visibility")) return Operation.UPLOAD;
        }
        if (path.startsWith("/api/laws/reports/")) return Operation.REPORT;
        if (path.contains("/search/") || path.equals("/api/laws") || path.contains("/by-sequence-number/"))
            return Operation.SEARCH;
        if (path.endsWith("/file") || path.contains("/view_attachment/") || path.contains("/download_attachment/"))
            return range ? Operation.RANGE : Operation.DOWNLOAD;
        return Operation.CATALOG;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String path = request.getServletPath();
        if (path.isEmpty()) path = request.getRequestURI().substring(request.getContextPath().length());
        Operation op = operation(request.getMethod(), path, request.getHeader("Range") != null);
        if (op == null) {
            chain.doFilter(request, response);
            return;
        }
        Gate gate = gates.get(op);
        var auth = SecurityContextHolder.getContext().getAuthentication();
        Long account = auth != null && auth.getPrincipal() instanceof SessionPrincipal p ? p.userId() : null;
        try {
            gate.enter(Objects.toString(request.getAttribute(AuthAbuseFilter.CLIENT_IP), "unknown"), account);
        } catch (AuthAbuseGuard.Throttled limited) {
            AuthAbuseFilter.reject(request, response, limited);
            return;
        }
        try {
            chain.doFilter(request, response);
        } finally {
            if (!request.isAsyncStarted()) gate.leave();
            else {
                // Keep the permit for the lifetime of the SSE response, including redispatch.
                var released = new AtomicBoolean();
                AsyncListener listener = new AsyncListener() {
                    public void onComplete(AsyncEvent event) { if (released.compareAndSet(false, true)) gate.leave(); }
                    public void onStartAsync(AsyncEvent event) { event.getAsyncContext().addListener(this); }
                    public void onTimeout(AsyncEvent event) {}
                    public void onError(AsyncEvent event) {}
                };
                try {
                    request.getAsyncContext().addListener(listener);
                } catch (IllegalStateException completed) {
                    if (released.compareAndSet(false, true)) gate.leave();
                }
            }
        }
    }
}
