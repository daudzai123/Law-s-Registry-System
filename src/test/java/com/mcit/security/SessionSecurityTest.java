package com.mcit.security;

import com.mcit.jwt.JwtUtilityClass;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.SignatureAlgorithm;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Date;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.junit.jupiter.api.Assertions.*;

class SessionSecurityTest {
    static final SessionPolicy POLICY = new SessionPolicy("test-issuer", "lawmis-api",
            Duration.ofMinutes(15), Duration.ofDays(7), Duration.ofSeconds(5), true,
            "https://law.example.test", Duration.ofMinutes(10));

    static String testKey() {
        byte[] bytes = new byte[64];
        new SecureRandom().nextBytes(bytes);
        return Base64.getEncoder().encodeToString(bytes);
    }

    @Test
    void otpMatchesIndependentHkdfFixtureAndPreUpgradeJwtStillValidates() {
        byte[] fixture = new byte[64];
        java.util.Arrays.fill(fixture, (byte) 42);
        var jwt = new JwtUtilityClass(Base64.getEncoder().encodeToString(fixture), POLICY);
        // Node crypto.hkdfSync with empty salt, the v2 info string and 32 output bytes.
        assertEquals("65bcbae4b4a95a655a0200425d552d7a112259b5ad855f66987245760a7ce077",
                jwt.otpHash("fixture"));
        assertNotEquals(jwt.credentialHash("password-recovery-otp-v2", "fixture"), jwt.otpHash("fixture"));
        UUID id = UUID.randomUUID();
        String existing = Jwts.builder().setSubject("123").claim("sid", id.toString())
                .setIssuer(POLICY.issuer()).setAudience(POLICY.audience()).claim("token_use", "session_access")
                .setExpiration(Date.from(Instant.now().plusSeconds(60)))
                .signWith(io.jsonwebtoken.security.Keys.hmacShaKeyFor(fixture), SignatureAlgorithm.HS512).compact();
        assertEquals(new JwtUtilityClass.AccessClaims(123, id), jwt.validateAccessToken(existing));
    }

    @Test
    void verifiesAccessClaimsAndRejectsInvalidAlgorithmPurposeAndExpiry() {
        String key = testKey();
        var jwt = new JwtUtilityClass(key, POLICY);
        var sessionId = UUID.randomUUID();
        String valid = jwt.generateToken(123, sessionId, Instant.now().plusSeconds(3600));
        assertEquals(new JwtUtilityClass.AccessClaims(123, sessionId), jwt.validateAccessToken(valid));
        assertNull(new JwtUtilityClass(testKey(), POLICY).validateAccessToken(valid));
        assertThrows(IllegalStateException.class, () -> new JwtUtilityClass("", POLICY));
        var signingKey = io.jsonwebtoken.security.Keys.hmacShaKeyFor(Base64.getDecoder().decode(key));
        for (String field : new String[] {"issuer", "audience", "purpose", "expiry", "missing-expiry", "algorithm"}) {
            String token = Jwts.builder().setSubject("123").claim("sid", sessionId.toString())
                    .setIssuer(field.equals("issuer") ? "wrong" : POLICY.issuer())
                    .setAudience(field.equals("audience") ? "wrong" : POLICY.audience())
                    .claim("token_use", field.equals("purpose") ? "password_reset" : "session_access")
                    .setExpiration(field.equals("missing-expiry") ? null :
                            Date.from(Instant.now().plusSeconds(field.equals("expiry") ? -60 : 60)))
                    .signWith(signingKey, field.equals("algorithm") ? SignatureAlgorithm.HS384 : SignatureAlgorithm.HS512)
                    .compact();
            assertNull(jwt.validateAccessToken(token), field);
        }
    }

    @Test
    void cookiesAreHttpOnlyAndCsrfRequiresExactOriginAndHeader() throws Exception {
        var jwt = new JwtUtilityClass(testKey(), POLICY);
        var response = new MockHttpServletResponse();
        var cookies = new SessionCookies(POLICY, jwt);
        cookies.write(response, new AuthSessions.Grant(123, UUID.randomUUID(), Instant.now().plusSeconds(900), "refresh"));
        cookies.writeReset(response, "reset");
        var headers = response.getHeaders(HttpHeaders.SET_COOKIE);
        assertEquals(4, headers.size());
        assertTrue(headers.stream().allMatch(header -> header.contains("HttpOnly")
                && header.contains("Secure") && header.contains("SameSite=Strict")));
        assertTrue(headers.stream().anyMatch(header -> header.startsWith("lawmis_reset=")
                && header.contains("Path=/api/users/reset-password")));

        var filter = new SessionCsrfFilter(POLICY);
        for (String origin : new String[] {"https://elsewhere.test", POLICY.browserOrigin()}) {
            var request = new MockHttpServletRequest("POST", "/api/session/refresh");
            request.setServletPath("/api/session/refresh");
            request.addHeader("Origin", origin);
            var blocked = new MockHttpServletResponse();
            filter.doFilter(request, blocked, (req, res) -> fail("Header was missing"));
            assertEquals(403, blocked.getStatus());
            request.addHeader("X-LawMIS-Request", "1");
            var result = new MockHttpServletResponse();
            filter.doFilter(request, result, (req, res) -> ((MockHttpServletResponse) res).setStatus(204));
            assertEquals(origin.equals(POLICY.browserOrigin()) ? 204 : 403, result.getStatus());
        }
    }
}
