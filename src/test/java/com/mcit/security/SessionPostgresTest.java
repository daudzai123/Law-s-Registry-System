package com.mcit.security;

import com.mcit.dto.ChangePasswordRequest;
import com.mcit.entity.User;
import com.mcit.jwt.JwtUtilityClass;
import com.mcit.repo.UserRepository;
import com.mcit.service.MyUserDetailService;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.function.Supplier;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.transaction.support.TransactionTemplate;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.Mockito.*;

class SessionPostgresTest {
    private static JdbcTemplate jdbc;
    private static TransactionTemplate transaction;
    private static AuthSessions sessions;
    private static JwtUtilityClass jwt;
    private static final BCryptPasswordEncoder ENCODER = new BCryptPasswordEncoder(4);

    @BeforeAll
    static void migrateDisposableDatabase() {
        String port = System.getenv("LAWMIS_PHASE2_TEST_PG_PORT");
        assumeTrue(port != null && port.matches("[0-9]{4,5}"),
                "No disposable LawMIS PostgreSQL port was supplied");
        var source = new DriverManagerDataSource(
                "jdbc:postgresql://127.0.0.1:" + port + "/lawmis_phase2_test", "lawmis_test", "");
        jdbc = new JdbcTemplate(source);
        assertEquals("lawmis_phase2_test", jdbc.queryForObject("SELECT current_database()", String.class));
        jdbc.execute("CREATE TABLE users (id bigint PRIMARY KEY, username text, password text, is_active boolean, role text)");
        var migration = new ResourceDatabasePopulator(new ClassPathResource("db/manual/V002__auth_sessions.sql"));
        migration.execute(source);
        migration.execute(source);
        transaction = new TransactionTemplate(new DataSourceTransactionManager(source));
        jwt = new JwtUtilityClass(SessionSecurityTest.testKey(), SessionSecurityTest.POLICY);
        sessions = new AuthSessions(jdbc, SessionSecurityTest.POLICY, jwt);
    }

    @Test
    void concurrentRefreshRotatesOnceAndLaterReplayRevokesAccess() throws Exception {
        var grant = start(1);
        var executor = Executors.newFixedThreadPool(2);
        try {
            var release = new CountDownLatch(1);
            var a = executor.submit(() -> { release.await(); return tx(() -> sessions.rotate(grant.refresh())); });
            var b = executor.submit(() -> { release.await(); return tx(() -> sessions.rotate(grant.refresh())); });
            release.countDown();
            var first = a.get();
            var second = b.get();
            assertNotEquals(first.overlap(), second.overlap());
            var winner = first.overlap() ? second.grant() : first.grant();
            assertNotNull(winner);
            assertNotEquals(grant.refresh(), winner.refresh());
            assertNotNull(sessions.activePrincipal(claims(winner)));
            jdbc.update("UPDATE lawmis_auth.refresh SET used_at=clock_timestamp() - interval '1 minute' WHERE token_hash=?",
                    jwt.credentialHash("refresh", grant.refresh()));
            assertNull(tx(() -> sessions.rotate(grant.refresh())).grant());
            assertNull(sessions.activePrincipal(claims(winner)));
            assertNull(tx(() -> sessions.rotate(winner.refresh())).grant());
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void logoutAndCurrentAccountStateAreEnforced() {
        var grant = start(2);
        var other = start(3);
        jdbc.update("UPDATE users SET role='ROLE_LAW_MANAGER' WHERE id=2");
        assertEquals("ROLE_LAW_MANAGER", sessions.activePrincipal(claims(grant)).getAuthorities()
                .iterator().next().getAuthority());
        assertEquals(2L, tx(() -> sessions.logout(grant.refresh(), claims(grant))));
        assertNull(sessions.activePrincipal(claims(grant)));
        jdbc.update("UPDATE users SET is_active=false WHERE id=3");
        assertNull(sessions.activePrincipal(claims(other)));
        assertNull(tx(() -> sessions.rotate(other.refresh())).grant());
        tx(() -> { sessions.revokeUser(3); return null; });
        jdbc.update("UPDATE users SET is_active=true WHERE id=3");
        assertNull(sessions.activePrincipal(claims(other)));
    }

    @Test
    void resetCredentialBindsCallerAndConsumesOnceAndPasswordChangeRevokes() {
        var grant = start(4);
        var other = start(5);
        var caller = sessions.activePrincipal(claims(grant));
        var distinct = sessions.activePrincipal(claims(other));
        String reset = tx(() -> sessions.issueReset(caller));
        assertNull(jwt.validateAccessToken(reset));
        assertNull(tx(() -> sessions.rotate(reset)).grant());
        assertFalse(tx(() -> sessions.consumeReset(distinct, reset)));
        assertFalse(tx(() -> sessions.consumeReset(caller, grant.refresh())));
        assertTrue(tx(() -> sessions.consumeReset(caller, reset)));
        assertFalse(tx(() -> sessions.consumeReset(caller, reset)));

        var user = new User();
        user.setId(4L);
        user.setIsActive(true);
        user.setPassword(jdbc.queryForObject("SELECT password FROM users WHERE id=4", String.class));
        var repository = mock(UserRepository.class);
        when(repository.findByIdForUpdate(4L)).thenReturn(Optional.of(user));
        when(repository.save(user)).thenAnswer(invocation -> {
            jdbc.update("UPDATE users SET password=? WHERE id=4", user.getPassword());
            return user;
        });
        var users = new MyUserDetailService(repository, ENCODER, sessions);
        tx(() -> {
            users.changePassword(4L, new ChangePasswordRequest("current", "changed", "changed"));
            return null;
        });
        assertNull(sessions.activePrincipal(claims(grant)));
        assertTrue(ENCODER.matches("changed", user.getPassword()));
    }

    private AuthSessions.Grant start(long userId) {
        String passwordHash = ENCODER.encode("current");
        jdbc.update("INSERT INTO users VALUES (?, ?, ?, true, 'ROLE_ADMIN')", userId, "user" + userId, passwordHash);
        return tx(() -> sessions.start(userId, passwordHash));
    }

    private JwtUtilityClass.AccessClaims claims(AuthSessions.Grant grant) {
        return jwt.validateAccessToken(jwt.generateToken(grant.userId(), grant.sessionId(), grant.expiresAt()));
    }

    private static <T> T tx(Supplier<T> work) {
        return transaction.execute(status -> work.get());
    }
}
