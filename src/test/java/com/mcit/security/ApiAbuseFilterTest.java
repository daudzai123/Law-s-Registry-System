package com.mcit.security;

import jakarta.servlet.FilterChain;
import java.io.IOException;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.*;
import org.springframework.mock.web.*;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import static com.mcit.security.ApiAbuseFilter.Operation.*;
import static org.junit.jupiter.api.Assertions.*;

class ApiAbuseFilterTest {
    private final AtomicLong clock = new AtomicLong();
    private final AuthAbuseFilter address = new AuthAbuseFilter(null, "127.0.0.1");
    private final ApiAbuseFilter filter = new ApiAbuseFilter(new ApiAbuseFilter.Policy(2, Map.of(
            SEARCH, new ApiAbuseFilter.Rule(3, 1, 2),
            STREAM, new ApiAbuseFilter.Rule(4, 4, 1))), clock::get);
    private static final String SEARCH_PATH = "/api/laws/public/search/byTitle";
    private static final String JOB = "/api/backup/create";
    private static final FilterChain OK = (req, res) -> {};

    @AfterEach void clear() { SecurityContextHolder.clearContext(); }

    private MockHttpServletRequest request(String path, String ip) {
        var req = new MockHttpServletRequest(path.equals(JOB) ? "POST" : "GET", path);
        req.setRemoteAddr(ip);
        return req;
    }

    private MockHttpServletResponse send(MockHttpServletRequest req, FilterChain work) throws Exception {
        var res = new MockHttpServletResponse();
        address.doFilter(req, res, (r, s) -> filter.doFilter(r, s, work));
        return res;
    }

    private void login(long id) {
        var user = new SessionPrincipal(id, UUID.randomUUID(), "user", "ROLE_ADMIN");
        SecurityContextHolder.getContext().setAuthentication(
                UsernamePasswordAuthenticationToken.authenticated(user, null, user.getAuthorities()));
    }

    @Test void sharedOfficeAndChangingSessions() throws Exception {
        login(1);
        assertEquals(200, send(request(SEARCH_PATH, "192.0.2.1"), OK).getStatus());
        login(1);
        var over = request(SEARCH_PATH, "192.0.2.2");
        over.addPreferredLocale(Locale.forLanguageTag("ps"));
        var denied = send(over, OK);
        assertEquals(429, denied.getStatus());
        assertEquals("60", denied.getHeader("Retry-After"));
        assertTrue(denied.getContentAsString().contains("غوښتنې"));
        login(2);
        assertEquals(200, send(request(SEARCH_PATH, "192.0.2.1"), OK).getStatus());
        assertEquals(200, send(request("/api/laws/reports/summary", "192.0.2.1"), OK).getStatus());
        clock.set(60000);
        assertEquals(200, send(request(SEARCH_PATH, "192.0.2.1"), OK).getStatus());
    }

    @Test void spoofingCannotRotateBudgetsAndCapacityDoesNotEvictLiveEntries() throws Exception {
        for (int i = 1; i <= 4; i++) {
            var req = request(SEARCH_PATH, "192.0.2.1");
            req.addHeader("X-Real-IP", "192.0.2." + i);
            req.addHeader("X-Forwarded-For", "192.0.2." + i);
            req.addPreferredLocale(Locale.forLanguageTag("fa"));
            var res = send(req, OK);
            assertEquals(i == 4 ? 429 : 200, res.getStatus());
            if (i == 4) assertTrue(res.getContentAsString().contains("درخواست"));
        }
        var trusted = request(SEARCH_PATH, "127.0.0.1");
        trusted.addHeader("X-Real-IP", "192.0.2.2");
        assertEquals(200, send(trusted, OK).getStatus());
        for (int i = 3; i < 100; i++)
            assertEquals(429, send(request(SEARCH_PATH, "192.0.2." + i), OK).getStatus());
        assertEquals(429, send(request(SEARCH_PATH, "192.0.2.1"), OK).getStatus());
        assertEquals(200, send(request(SEARCH_PATH, "192.0.2.2"), OK).getStatus());
        clock.set(60000);
        assertEquals(200, send(request(SEARCH_PATH, "192.0.2.3"), OK).getStatus());
    }

    @Test void longBackupRejectsOverlapAndReleasesOnFailure() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var pool = Executors.newSingleThreadExecutor();
        try {
            var job = pool.submit(() -> send(request(JOB, "192.0.2.1"), (req, res) -> {
                entered.countDown();
                try { assertTrue(release.await(5, TimeUnit.SECONDS)); }
                catch (InterruptedException ex) { throw new IOException(ex); }
            }));
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            clock.set(3600000);
            var res = send(request(JOB, "192.0.2.2"), OK);
            assertEquals(429, res.getStatus());
            assertEquals("1", res.getHeader("Retry-After"));
            assertEquals(200, send(request("/api/backup/restore-progress/1", "192.0.2.2"), OK).getStatus());
            release.countDown();
            assertEquals(200, job.get(5, TimeUnit.SECONDS).getStatus());
            assertThrows(IOException.class, () -> send(request(JOB, "192.0.2.1"), (r, s) -> { throw new IOException(); }));
            assertEquals(200, send(request(JOB, "192.0.2.1"), OK).getStatus());
        } finally { release.countDown(); pool.shutdownNow(); }
    }

    @Test void openStreamsHoldPermitsUntilCompletion() throws Exception {
        String path = "/api/backup/restore-progress/job/stream";
        var stream = request(path, "192.0.2.1");
        stream.setAsyncSupported(true);
        send(stream, (r, s) -> r.startAsync(r, s));
        assertEquals(429, send(request(path, "192.0.2.2"), OK).getStatus());
        stream.getAsyncContext().complete();
        assertEquals(200, send(request(path, "192.0.2.2"), OK).getStatus());
    }

    @Test void operationsRemainSeparate() {
        String file = "/api/laws/public/documents/8/file";
        assertEquals(RANGE, ApiAbuseFilter.operation("GET", file, true));
        assertEquals(DOWNLOAD, ApiAbuseFilter.operation("GET", file, false));
        assertEquals(UPLOAD, ApiAbuseFilter.operation("PATCH", "/api/laws/7", false));
        assertEquals(BACKUP, ApiAbuseFilter.operation("POST", "/api/backup/restore/upload", false));
        assertEquals(CATALOG, ApiAbuseFilter.operation("GET", "/api/laws/public/document-index", false));
        assertEquals(EVENT, ApiAbuseFilter.operation("POST", "/api/laws/public/page-view", false));
        assertNull(ApiAbuseFilter.operation("POST", "/api/users/validate-otp-code", false));
        assertNull(ApiAbuseFilter.operation("POST", "/api/auth/authenticate", false));
    }
}
