package com.mcit.security;

import com.mcit.controller.AccountController;
import com.mcit.entity.User;
import com.mcit.enums.Role;
import com.mcit.exception.GlobalExceptionHandler;
import com.mcit.repo.UserRepository;
import com.mcit.service.ActivityLogService;
import com.mcit.service.MyUserDetailService;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.authentication.ProviderManager;
import org.springframework.security.authentication.dao.DaoAuthenticationProvider;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Optional;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class AuthAbuseGuardTest {
    private AuthAbuseGuard guard(Clock clock) {
        return new AuthAbuseGuard(new AuthAbuseGuard.Policy(
                5, Duration.ofMinutes(15), 6, Duration.ofSeconds(2), Duration.ofMinutes(1),
                20, 20, 3, 40, 5, 20, 5, Duration.ofMinutes(5), Duration.ofMinutes(1),
                Duration.ofHours(1), Duration.ofMinutes(5), 18, Duration.ofMinutes(1)), clock);
    }

    @Test
    void aliasesShareReservationsConcurrently() throws Exception {
        var guard = guard(Clock.systemUTC());
        var executor = Executors.newFixedThreadPool(8);
        var held = new ArrayList<AuthAbuseGuard.LoginAttempt>();
        try {
            var tasks = new ArrayList<java.util.concurrent.Callable<AuthAbuseGuard.LoginAttempt>>();
            for (int i = 0; i < 16; i++) {
                String alias = i % 2 == 0 ? "user" : "user@example.test";
                tasks.add(() -> {
                    try (var submitted = guard.beginLoginIdentifier(alias)) {
                        return guard.beginLogin("123");
                    } catch (AuthAbuseGuard.Throttled ex) {
                        return null;
                    }
                });
            }
            for (var result : executor.invokeAll(tasks)) {
                var attempt = result.get();
                if (attempt != null) held.add(attempt);
            }
            assertEquals(5, held.size());
            held.forEach(AuthAbuseGuard.LoginAttempt::failed);
            assertThrows(AuthAbuseGuard.Throttled.class, () -> guard.beginLogin("123"));
        } finally {
            held.forEach(AuthAbuseGuard.LoginAttempt::close);
            executor.shutdownNow();
        }
    }

    @Test
    void identifierFloodPreservesKnownBudgetsAndExpiredCountersRelease() {
        Clock clock = mock(Clock.class);
        when(clock.millis()).thenReturn(0L);
        var guard = guard(clock);
        for (int i = 0; i < 50; i++) {
            try (var attempt = guard.beginLoginIdentifier("unverified:" + i)) {
                attempt.failed();
            }
        }
        for (int i = 0; i < 5; i++) {
            try (var attempt = guard.beginLogin("123")) {
                attempt.failed();
            }
        }
        assertThrows(AuthAbuseGuard.Throttled.class, () -> guard.beginLogin("123"));
        when(clock.millis()).thenReturn(Duration.ofMinutes(15).toMillis());
        try (var attempt = guard.beginLogin("123")) {
            attempt.succeeded();
        }
    }

    @Test
    void ignoresForgedHeadersAndUsesExactTrustedProxy() {
        var filter = new AuthAbuseFilter(guard(Clock.systemUTC()), "127.0.0.1");
        var request = new MockHttpServletRequest();
        request.setRemoteAddr("192.0.2.1");
        request.addHeader("X-Real-IP", "192.0.2.2");
        request.addHeader("X-Forwarded-For", "192.0.2.3");
        assertEquals("192.0.2.1", filter.clientAddress(request));
        request.setRemoteAddr("127.0.0.1");
        assertEquals("192.0.2.2", filter.clientAddress(request));
        request.addHeader("X-Real-IP", "192.0.2.4");
        assertEquals("127.0.0.1", filter.clientAddress(request));
    }

    @Test
    void recoveryScopesAreIndependent() {
        var guard = guard(Clock.systemUTC());
        for (int i = 0; i < 5; i++) {
            guard.checkRecoveryAccount(AuthAbuseGuard.Operation.OTP, "account:123");
        }
        assertThrows(AuthAbuseGuard.Throttled.class,
                () -> guard.checkRecoveryAccount(AuthAbuseGuard.Operation.OTP, "account:123"));
        guard.checkRecoveryAccount(AuthAbuseGuard.Operation.RESET_REQUEST, "account:123");
        guard.checkRecoveryAccount(AuthAbuseGuard.Operation.RESET_COMPLETE, "account:123");
    }

    @Test
    void bcryptLoginWorksAndBothPublicLimitsReturnRetryAfter() throws Exception {
        var guard = guard(Clock.systemUTC());
        var repository = mock(UserRepository.class);
        var encoder = new BCryptPasswordEncoder(4);
        var user = new User();
        user.setId(123L);
        user.setIsActive(true);
        user.setUsername("user");
        user.setRole(Role.values()[0]);
        user.setPassword(encoder.encode("sample-password"));
        when(repository.findByUsername("user")).thenReturn(Optional.of(user));
        when(repository.findByEmail("user@example.test")).thenReturn(Optional.of(user));
        var provider = new DaoAuthenticationProvider();
        provider.setUserDetailsService(new MyUserDetailService(repository, encoder, mock(AuthSessions.class)));
        provider.setPasswordEncoder(encoder);
        var controller = new AccountController();
        ReflectionTestUtils.setField(controller, "userRepository", repository);
        ReflectionTestUtils.setField(controller, "abuseGuard", guard);
        ReflectionTestUtils.setField(controller, "authenticationManager", new ProviderManager(provider));
        ReflectionTestUtils.setField(controller, "sessions", mock(AuthSessions.class));
        ReflectionTestUtils.setField(controller, "cookies", mock(SessionCookies.class));
        ReflectionTestUtils.setField(controller, "activityLogService", mock(ActivityLogService.class));
        var mvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new GlobalExceptionHandler())
                .addFilters(new AuthAbuseFilter(guard, "")).build();

        mvc.perform(login("user", "sample-password")).andExpect(status().isNoContent());
        mvc.perform(login("user@example.test", "sample-password")).andExpect(status().isNoContent());
        for (int i = 0; i < 5; i++) {
            mvc.perform(login("user", "incorrect")).andExpect(status().isUnauthorized());
        }
        mvc.perform(login("user@example.test", "sample-password")).andExpect(status().isUnauthorized());
        mvc.perform(login("user", "incorrect")).andExpect(status().isTooManyRequests())
                .andExpect(header().exists("Retry-After"));

        for (int i = 9; i < 20; i++) {
            mvc.perform(login("user", "incorrect")).andExpect(status().isTooManyRequests());
        }
        var response = mvc.perform(login("new-identifier", "incorrect"))
                .andExpect(status().isTooManyRequests()).andExpect(header().exists("Retry-After"))
                .andReturn().getResponse();
        assertTrue(Long.parseLong(response.getHeader("Retry-After")) > 0);
    }

    private org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder login(
            String identifier, String password) {
        return post("/api/auth/authenticate").servletPath("/api/auth/authenticate").contentType("application/json")
                .content("{\"identifier\":\"" + identifier + "\",\"password\":\"" + password + "\"}");
    }
}
