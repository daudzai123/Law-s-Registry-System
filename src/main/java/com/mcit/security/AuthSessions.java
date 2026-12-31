package com.mcit.security;

import java.security.SecureRandom;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.Objects;
import java.util.UUID;
import com.mcit.jwt.JwtUtilityClass;
import com.mcit.jwt.JwtUtilityClass.AccessClaims;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class AuthSessions {
    private final JdbcTemplate jdbc;
    private final SessionPolicy policy;
    private final JwtUtilityClass jwt;
    private final SecureRandom random = new SecureRandom();

    public AuthSessions(JdbcTemplate jdbc, SessionPolicy policy, JwtUtilityClass jwt) {
        this.jdbc = jdbc;
        this.policy = policy;
        this.jwt = jwt;
    }

    public record Grant(long userId, UUID sessionId, Instant expiresAt, String refresh) {
        @Override public String toString() { return "Session grant [redacted]"; }
    }
    public record Rotation(Grant grant, boolean overlap) {}
    private record Stored(UUID sessionId, Instant expiresAt, Instant usedAt) {}
    private record LockedUser(String password, boolean active) {}

    @Transactional
    public Grant start(long userId, String verifiedPasswordHash) {
        LockedUser user = lockUser(userId);
        if (user == null || !user.active() || !Objects.equals(user.password(), verifiedPasswordHash)) {
            throw new BadCredentialsException("Invalid credentials");
        }
        UUID id = UUID.randomUUID();
        Instant expiry = Instant.now().plus(policy.refreshLifetime());
        jdbc.update("INSERT INTO lawmis_auth.session(id,user_id,expires_at) VALUES (?,?,?)", id, userId, sqlTime(expiry));
        return new Grant(userId, id, expiry, insertRefresh(id));
    }

    @Transactional
    public Rotation rotate(String token) {
        if (!validShape(token)) return new Rotation(null, false);
        Instant receivedAt = Instant.now();
        String hash = jwt.credentialHash("refresh", token);
        Long userId = jdbc.query("""
                SELECT s.user_id FROM lawmis_auth.session s JOIN lawmis_auth.refresh r ON r.session_id=s.id
                WHERE r.token_hash=?
                """, (rs, n) -> rs.getLong(1), hash).stream().findFirst().orElse(null);
        if (userId == null) return new Rotation(null, false);
        LockedUser user = lockUser(userId);
        if (user == null || !user.active()) return new Rotation(null, false);
        Stored stored = jdbc.query("""
                SELECT s.id,s.expires_at,r.used_at FROM lawmis_auth.session s
                JOIN lawmis_auth.refresh r ON r.session_id=s.id
                WHERE r.token_hash=? AND s.revoked_at IS NULL AND s.expires_at>clock_timestamp()
                FOR UPDATE OF s
                """, (rs, n) -> {
            var usedAt = rs.getObject(3, OffsetDateTime.class);
            return new Stored(rs.getObject(1, UUID.class), rs.getObject(2, OffsetDateTime.class).toInstant(),
                    usedAt == null ? null : usedAt.toInstant());
        }, hash).stream().findFirst().orElse(null);
        if (stored == null) return new Rotation(null, false);
        Instant now = Instant.now();
        if (stored.usedAt() != null) {
            // A concurrent duplicate cannot obtain either the successor token or an access token.
            if (stored.usedAt().plus(policy.refreshOverlap()).isAfter(receivedAt)) return new Rotation(null, true);
            revoke(stored.sessionId());
            return new Rotation(null, false);
        }
        jdbc.update("UPDATE lawmis_auth.refresh SET used_at=? WHERE token_hash=?", sqlTime(now), hash);
        return new Rotation(new Grant(userId, stored.sessionId(), stored.expiresAt(), insertRefresh(stored.sessionId())), false);
    }

    public SessionPrincipal activePrincipal(AccessClaims claims) {
        if (claims == null) return null;
        return jdbc.query("""
                SELECT u.username,u.role FROM lawmis_auth.session s JOIN users u ON u.id=s.user_id
                WHERE s.id=? AND s.user_id=? AND s.revoked_at IS NULL
                    AND s.expires_at>clock_timestamp() AND u.is_active IS TRUE AND u.role IS NOT NULL
                """, (rs, n) -> new SessionPrincipal(claims.userId(), claims.sessionId(), rs.getString(1), rs.getString(2)), claims.sessionId(), claims.userId()).stream().findFirst().orElse(null);
    }

    private LockedUser lockUser(long userId) {
        return jdbc.query("SELECT password,is_active FROM users WHERE id=? FOR UPDATE",
                (rs, n) -> new LockedUser(rs.getString(1), rs.getBoolean(2)), userId).stream().findFirst().orElse(null);
    }

    @Transactional
    public Long logout(String refresh, AccessClaims access) {
        Long actor = null;
        if (validShape(refresh)) {
            actor = jdbc.query("""
                    UPDATE lawmis_auth.session SET revoked_at=clock_timestamp()
                    WHERE revoked_at IS NULL AND id=(SELECT session_id FROM lawmis_auth.refresh WHERE token_hash=?)
                    RETURNING user_id
                    """, (rs, row) -> rs.getLong(1), jwt.credentialHash("refresh", refresh)).stream().findFirst().orElse(null);
        }
        if (access != null) {
            revoke(access.sessionId());
            if (actor == null) actor = access.userId();
        }
        return actor;
    }

    // Called inside the same transaction that changes the locked user record.
    @Transactional
    public void revokeUser(long userId) {
        jdbc.update("UPDATE lawmis_auth.session SET revoked_at=clock_timestamp() WHERE user_id=? AND revoked_at IS NULL", userId);
        discardResets(userId);
    }

    // Caller holds the account lock. A new challenge also supersedes prior reset grants.
    @Transactional
    public void discardResets(long userId) {
        jdbc.update("DELETE FROM lawmis_auth.reset WHERE user_id=?", userId);
    }

    @Transactional
    public void revokeAll() {
        jdbc.update("UPDATE lawmis_auth.session SET revoked_at=clock_timestamp() WHERE revoked_at IS NULL");
    }

    @Scheduled(cron = "0 13 3 * * *")
    public void removeExpired() {
        jdbc.update("DELETE FROM lawmis_auth.reset WHERE expires_at<=clock_timestamp()");
        jdbc.update("DELETE FROM lawmis_auth.session WHERE expires_at<=clock_timestamp()");
    }

    private void revoke(UUID id) {
        jdbc.update("UPDATE lawmis_auth.session SET revoked_at=clock_timestamp() WHERE id=? AND revoked_at IS NULL", id);
    }

    private String insertRefresh(UUID id) {
        String token = newCredential();
        jdbc.update("INSERT INTO lawmis_auth.refresh(token_hash,session_id) VALUES (?,?)", jwt.credentialHash("refresh", token), id);
        return token;
    }

    @Transactional
    public String issueReset(SessionPrincipal caller) {
        LockedUser user = lockUser(caller.userId());
        if (user == null || !user.active()) return null;
        String token = newCredential();
        int inserted = jdbc.update("""
                INSERT INTO lawmis_auth.reset(token_hash, session_id, user_id, expires_at)
                SELECT ?, id, user_id, ? FROM lawmis_auth.session
                WHERE id=? AND user_id=? AND revoked_at IS NULL AND expires_at>clock_timestamp()
                """, jwt.credentialHash("reset", token), sqlTime(Instant.now().plus(policy.resetLifetime())),
                caller.sessionId(), caller.userId());
        return inserted == 1 ? token : null;
    }

    // The password update and revocation run in the same transaction as this deletion.
    @Transactional
    public boolean consumeReset(SessionPrincipal caller, String token) {
        if (!validShape(token)) return false;
        LockedUser user = lockUser(caller.userId());
        if (user == null || !user.active()) return false;
        return jdbc.update("""
                DELETE FROM lawmis_auth.reset r USING lawmis_auth.session s
                WHERE r.token_hash=? AND r.user_id=? AND r.session_id=? AND s.id=r.session_id
                  AND s.user_id=r.user_id AND s.revoked_at IS NULL AND s.expires_at>clock_timestamp()
                  AND r.expires_at>clock_timestamp()
                """, jwt.credentialHash("reset", token), caller.userId(), caller.sessionId()) == 1;
    }

    private String newCredential() {
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static boolean validShape(String token) {
        return token != null && token.length() == 43 && token.matches("[A-Za-z0-9_-]+");
    }

    private static OffsetDateTime sqlTime(Instant instant) {
        return instant.atOffset(ZoneOffset.UTC);
    }
}
