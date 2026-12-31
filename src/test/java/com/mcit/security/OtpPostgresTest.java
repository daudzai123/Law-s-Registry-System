package com.mcit.security;

import com.mcit.dto.ResetPasswordOTPRequest;
import com.mcit.dto.ResetPasswordRequest;
import com.mcit.entity.ForgotPassword;
import com.mcit.entity.User;
import com.mcit.enums.Role;
import com.mcit.jwt.JwtUtilityClass;
import com.mcit.repo.ForgotPasswordRepository;
import com.mcit.repo.UserRepository;
import com.mcit.service.ForgotPasswordService;
import jakarta.mail.Multipart;
import jakarta.mail.Session;
import jakarta.mail.internet.MimeMessage;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.jpa.repository.support.JpaRepositoryFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.orm.jpa.*;
import org.springframework.orm.jpa.persistenceunit.PersistenceManagedTypes;
import org.springframework.orm.jpa.vendor.HibernateJpaVendorAdapter;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@EnabledIfEnvironmentVariable(named = "LAWMIS_OTP_TEST_PORT", matches = "[0-9]{4,5}")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class OtpPostgresTest {
    private final LocalContainerEntityManagerFactoryBean factory = new LocalContainerEntityManagerFactoryBean();
    private final ForgotPasswordService recovery = new ForgotPasswordService();
    private final BCryptPasswordEncoder encoder = new BCryptPasswordEncoder(4);
    private final Map<String,String> inbox = new ConcurrentHashMap<>();
    private UserRepository users;
    private ForgotPasswordRepository challenges;
    private AuthSessions sessions;
    private JwtUtilityClass key;
    private TransactionTemplate tx;
    private JdbcTemplate jdbc;

    @BeforeAll void setup() {
        var ds = new DriverManagerDataSource("jdbc:postgresql://127.0.0.1:" + System.getenv("LAWMIS_OTP_TEST_PORT")
                + "/lawmis_otp_test", "lawmis_otp_test", System.getenv("LAWMIS_OTP_TEST_PASSWORD"));
        jdbc = new JdbcTemplate(ds);
        assertEquals("lawmis_otp_test", jdbc.queryForObject("select current_database()", String.class));
        assertEquals(0, jdbc.queryForObject("select count(*) from pg_tables where schemaname in ('public','lawmis_auth')", Integer.class));
        new ResourceDatabasePopulator(new ClassPathResource("db/manual/V002__auth_sessions.sql")).execute(ds);
        factory.setDataSource(ds);
        factory.setManagedTypes(PersistenceManagedTypes.of(User.class.getName(), ForgotPassword.class.getName()));
        factory.setJpaVendorAdapter(new HibernateJpaVendorAdapter());
        factory.setJpaPropertyMap(Map.of("hibernate.hbm2ddl.auto", "create-only",
                "hibernate.physical_naming_strategy", "org.hibernate.boot.model.naming.CamelCaseToUnderscoresNamingStrategy"));
        factory.afterPropertiesSet();
        var emf = factory.getObject();
        tx = new TransactionTemplate(new JpaTransactionManager(emf));
        var repos = new JpaRepositoryFactory(SharedEntityManagerCreator.createSharedEntityManager(emf));
        users = repos.getRepository(UserRepository.class);
        challenges = repos.getRepository(ForgotPasswordRepository.class);
        key = new JwtUtilityClass(SessionSecurityTest.testKey(), SessionSecurityTest.POLICY);
        sessions = new AuthSessions(jdbc, SessionSecurityTest.POLICY, key);
        var mail = mock(JavaMailSender.class);
        when(mail.createMimeMessage()).thenAnswer(i -> new MimeMessage(Session.getInstance(new Properties())));
        doAnswer(i -> {
            MimeMessage message = i.getArgument(0);
            assertEquals(1, message.getAllRecipients().length);
            Object body = message.getContent();
            while (body instanceof Multipart parts) body = parts.getBodyPart(0).getContent();
            var match = Pattern.compile(">([a-z0-9]{6}) *</span>").matcher(body.toString());
            assertTrue(match.find());
            inbox.put(message.getAllRecipients()[0].toString(), match.group(1));
            return null;
        }).when(mail).send(any(MimeMessage.class));
        var policy = mock(AuthAbuseGuard.Policy.class);
        when(policy.resetRequestWindow()).thenReturn(Duration.ofHours(1));
        when(policy.otpWindow()).thenReturn(Duration.ofMinutes(5));
        when(policy.resetRequestsPerAccount()).thenReturn(3);
        when(policy.otpPerAccount()).thenReturn(5);
        ReflectionTestUtils.setField(recovery, "limits", policy);
        ReflectionTestUtils.setField(recovery, "credentials", key);
        ReflectionTestUtils.setField(recovery, "sessions", sessions);
        ReflectionTestUtils.setField(recovery, "javaMailSender", mail);
        ReflectionTestUtils.setField(recovery, "passwordEncoder", encoder);
        ReflectionTestUtils.setField(recovery, "userRepository", users);
        ReflectionTestUtils.setField(recovery, "forgotPasswordRepository", challenges);
    }

    @AfterAll void close() { factory.destroy(); }

    private <T> T run(Supplier<T> work) { return tx.execute(status -> work.get()); }

    private SessionPrincipal account(String name) {
        var user = new User();
        user.setUsername(name);
        user.setEmail(name + "@example.test");
        user.setRole(Role.ROLE_ADMIN);
        user.setPassword(encoder.encode("existing-pass"));
        run(() -> users.save(user));
        return login(user);
    }

    private SessionPrincipal login(User user) {
        var grant = run(() -> sessions.start(user.getId(), user.getPassword()));
        return new SessionPrincipal(user.getId(), grant.sessionId(), user.getUsername(), user.getRole().name());
    }

    private String send(SessionPrincipal principal, String address) {
        return run(() -> recovery.createOtpCode(new ResetPasswordOTPRequest(address), principal)).getBody();
    }

    private String issue(SessionPrincipal principal) {
        String address = principal.getUsername() + "@example.test";
        inbox.remove(address);
        send(principal, address);
        assertTrue(inbox.containsKey(address));
        return inbox.get(address);
    }

    private String verifyCode(SessionPrincipal principal, String code) {
        return run(() -> recovery.validateOtpCode(new ResetPasswordRequest("", "", code), principal));
    }

    private boolean reset(SessionPrincipal principal, String token) {
        return run(() -> recovery.requestPasswordReset(token,
                new ResetPasswordRequest("replacement-pass", "replacement-pass", ""), principal))
                .getStatusCode().is2xxSuccessful();
    }

    private <T> List<T> race(Supplier<T> action) throws Exception {
        var pool = Executors.newFixedThreadPool(2);
        var barrier = new CyclicBarrier(2);
        Callable<T> task = () -> { barrier.await(5, TimeUnit.SECONDS); return action.get(); };
        try {
            var a = pool.submit(task);
            var b = pool.submit(task);
            return Arrays.asList(a.get(15, TimeUnit.SECONDS), b.get(15, TimeUnit.SECONDS));
        } finally { pool.shutdownNow(); }
    }

    @Test void onlyOneVerificationAndResetWins() throws Exception {
        var owner = account("owner");
        var other = account("unrelated");
        var second = login(users.findById(owner.userId()).orElseThrow());
        String code = issue(owner);
        assertNull(verifyCode(second, code));
        var results = race(() -> verifyCode(owner, code));
        assertEquals(1, results.stream().filter(Objects::nonNull).count());
        assertNull(verifyCode(owner, code));
        String token = results.stream().filter(Objects::nonNull).findFirst().orElseThrow();
        assertFalse(reset(other, token));
        assertFalse(reset(second, token));
        assertEquals(1, Collections.frequency(race(() -> reset(owner, token)), true));
        assertFalse(reset(owner, token));
        assertTrue(encoder.matches("replacement-pass", users.findById(owner.userId()).orElseThrow().getPassword()));
        assertTrue(encoder.matches("existing-pass", users.findById(other.userId()).orElseThrow().getPassword()));
        for (var principal : List.of(owner, second, other)) {
            var active = sessions.activePrincipal(new JwtUtilityClass.AccessClaims(principal.userId(), principal.sessionId()));
            assertEquals(principal == other, active != null);
        }
    }

    @Test void genericDeliveryAndBinding() {
        var a = account("first");
        var b = account("second");
        var unknown = send(a, "absent@example.test");
        assertEquals(unknown, send(a, "second@example.test"));
        assertFalse(inbox.containsKey("second@example.test"));
        assertEquals(unknown, send(a, "first@example.test"));
        String first = inbox.get("first@example.test");
        assertNotNull(first);
        String second = issue(b);
        assertNull(verifyCode(b, first));
        assertNotNull(verifyCode(b, second));
        var row = challenges.findAll().stream().filter(c -> c.getUser().getId().equals(a.userId())).findFirst().orElseThrow();
        assertTrue(row.getOtpCode().matches("v2:[0-9a-f]{64}"));
        String next = issue(a);
        assertNull(verifyCode(a, first));
        String reset = verifyCode(a, next);
        assertNotNull(reset);
        issue(a);
        assertFalse(reset(a, reset));
        inbox.remove("first@example.test");
        assertEquals(unknown, send(a, "first@example.test"));
        assertFalse(inbox.containsKey("first@example.test"));
    }

    @Test void validOldMacIsRejectedButOldAttemptsStillCount() {
        var a = account("transition");
        String code = issue(a);
        long id = jdbc.queryForObject("select id from forgot_password where user_id=?", Long.class, a.userId());
        String address = Base64.getEncoder().encodeToString("transition@example.test".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        String old = key.credentialHash("password-recovery-otp-v1",
                a.userId() + ":" + a.sessionId() + ":" + id + ":" + address + ":" + code);
        jdbc.update("update forgot_password set otp_code=? where id=?",
                "v1:" + old + (":" + System.currentTimeMillis()).repeat(4), id);
        assertNull(verifyCode(a, code));
        String fresh = issue(a);
        assertNull(verifyCode(a, "000000"));
        assertNull(verifyCode(a, fresh));
        var b = account("renewed");
        issue(b);
        jdbc.update("update forgot_password set otp_code=? where user_id=?", "v1:" + old, b.userId());
        assertNotNull(verifyCode(b, issue(b)));
    }

    @Test void expiryLegacyAndAttemptBudgetSurviveResends() {
        var a = account("limited");
        jdbc.update("insert into forgot_password(user_id, otp_code, is_used, created_date, otp_expiration_date) "
                + "values (?, ?, false, now(), now()+interval '5 minutes')", a.userId(), "legacy");
        assertNull(verifyCode(a, "legacy"));
        String code = issue(a);
        jdbc.update("update forgot_password set otp_expiration_date = now()-interval '1 day' where user_id=?", a.userId());
        assertNull(verifyCode(a, code));
        issue(a);
        for (int i = 0; i < 4; i++) assertNull(verifyCode(a, "000000"));
        String newest = issue(a);
        assertNull(verifyCode(a, "000000"));
        assertNull(verifyCode(a, newest));
    }
}
