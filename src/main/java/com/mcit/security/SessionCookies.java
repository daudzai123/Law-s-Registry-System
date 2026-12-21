package com.mcit.security;

import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.time.Duration;
import java.time.Instant;
import com.mcit.jwt.JwtUtilityClass;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.stereotype.Component;

@Component
public class SessionCookies {
    public static final String ACCESS = "lawmis_access";
    public static final String REFRESH = "lawmis_refresh";
    private static final String RESET = "lawmis_reset";
    private static final String RESET_PATH = "/api/users/reset-password";
    private final SessionPolicy policy;
    private final JwtUtilityClass jwt;

    public SessionCookies(SessionPolicy policy, JwtUtilityClass jwt) {
        this.policy = policy;
        this.jwt = jwt;
    }

    public void write(HttpServletResponse response, AuthSessions.Grant grant) {
        Duration remaining = Duration.between(Instant.now(), grant.expiresAt());
        Duration access = remaining.compareTo(policy.accessLifetime()) < 0 ? remaining : policy.accessLifetime();
        write(response, ACCESS, jwt.generateToken(grant.userId(), grant.sessionId(), grant.expiresAt()), "/api", access);
        write(response, REFRESH, grant.refresh(), "/", remaining);
        clearLegacy(response);
    }

    public void clear(HttpServletResponse response) {
        write(response, ACCESS, "", "/api", Duration.ZERO);
        write(response, REFRESH, "", "/", Duration.ZERO);
        clearReset(response);
        clearLegacy(response);
    }

    public void writeReset(HttpServletResponse response, String token) {
        write(response, RESET, token, RESET_PATH, policy.resetLifetime());
    }

    public String readReset(HttpServletRequest request) {
        return read(request, RESET);
    }

    public void clearReset(HttpServletResponse response) {
        write(response, RESET, "", RESET_PATH, Duration.ZERO);
    }

    private void clearLegacy(HttpServletResponse response) {
        write(response, "token", "", "/", Duration.ZERO);
    }

    private void write(HttpServletResponse response, String name, String value, String path, Duration age) {
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
        response.addHeader(HttpHeaders.SET_COOKIE, ResponseCookie.from(name, value)
                .httpOnly(true).secure(policy.secureCookies()).sameSite("Strict").path(path)
                .maxAge(age.isNegative() ? Duration.ZERO : age).build().toString());
    }

    static String read(HttpServletRequest request, String name) {
        if (request.getCookies() == null) return null;
        String value = null;
        for (Cookie cookie : request.getCookies()) {
            if (!name.equals(cookie.getName())) continue;
            if (value != null) return null;
            value = cookie.getValue();
        }
        return value;
    }
}
