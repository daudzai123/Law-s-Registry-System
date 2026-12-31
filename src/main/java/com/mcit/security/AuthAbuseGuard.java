package com.mcit.security;

import java.time.Clock;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Map;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import javax.crypto.Mac;
import javax.crypto.KeyGenerator;
import java.security.GeneralSecurityException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.stereotype.Service;

@Service
@EnableConfigurationProperties(AuthAbuseGuard.Policy.class)
public class AuthAbuseGuard {
    @ConfigurationProperties("lawmis.auth-abuse")
    public record Policy(
            @DefaultValue("5") int loginFailures,
            @DefaultValue("15m") Duration loginWindow,
            @DefaultValue("3") int backoffAfter,
            @DefaultValue("2s") Duration initialBackoff,
            @DefaultValue("1m") Duration maxBackoff,
            @DefaultValue("20") int loginPerIp,
            @DefaultValue("20") int resetRequestsPerIp,
            @DefaultValue("3") int resetRequestsPerAccount,
            @DefaultValue("40") int otpPerIp,
            @DefaultValue("5") int otpPerAccount,
            @DefaultValue("20") int resetCompletionsPerIp,
            @DefaultValue("5") int resetCompletionsPerAccount,
            @DefaultValue("5m") Duration resetCompletionWindow,
            @DefaultValue("1m") Duration ipWindow,
            @DefaultValue("1h") Duration resetRequestWindow,
            @DefaultValue("5m") Duration otpWindow,
            @DefaultValue("20000") int maxKeys,
            @DefaultValue("1m") Duration logInterval) {
        public Policy {
            if (loginFailures < 1 || backoffAfter < 1 || maxKeys < PARTITIONS * 2 || loginPerIp < 1
                    || resetRequestsPerIp < 1 || resetRequestsPerAccount < 1
                    || resetCompletionsPerAccount < 1 || resetCompletionWindow.toMillis() < 1
                    || otpPerIp < 1 || otpPerAccount < 1 || resetCompletionsPerIp < 1
                    || loginWindow.toMillis() < 1 || initialBackoff.toMillis() < 1
                    || maxBackoff.compareTo(initialBackoff) < 0 || logInterval.toMillis() < 1
                    || ipWindow.toMillis() < 1
                    || resetRequestWindow.toMillis() < 1 || otpWindow.toMillis() < 1) {
                throw new IllegalArgumentException("Invalid authentication abuse limits");
            }
        }
    }

    public enum Operation { LOGIN, RESET_REQUEST, OTP, RESET_COMPLETE }
    private enum Scope { IP, ACCOUNT, IDENTIFIER }
    private static final int PARTITIONS = 9;
    private record Budget(Operation operation, Scope scope) {}
    private static final class Partition {
        final Map<String, Counter> exact = new HashMap<>();
        final Map<Integer, Counter> overflow = new HashMap<>();
        long nextSweep = Long.MIN_VALUE;
    }
    private static final class Counter {
        final ArrayDeque<Long> expires = new ArrayDeque<>();
        int inFlight;
        long blockedUntil;
        final boolean shared;
        Counter(boolean shared) { this.shared = shared; }
    }

    public static final class Throttled extends RuntimeException {
        private final long retryAfter;
        public Throttled(long retryAfter) {
            super("Too many attempts. Try again later.");
            this.retryAfter = retryAfter;
        }
        public String message(java.util.Locale locale) {
            return switch (locale.getLanguage()) {
                case "ps" -> "غوښتنې ډېرې دي. لږ وروسته بیا هڅه وکړئ.";
                case "fa", "prs", "dr" -> "تعداد درخواست‌ها زیاد است. کمی بعد دوباره تلاش کنید.";
                default -> getMessage();
            };
        }
        public long retryAfter() { return retryAfter; }
    }

    private static final Logger LOG = LoggerFactory.getLogger(AuthAbuseGuard.class);
    private final Map<Budget, Partition> partitions = new HashMap<>();
    private final Map<String, Long> lastLog = new HashMap<>();
    private final Policy policy;
    private final Clock clock;
    private final Mac overflowHash = newOverflowHash();
    private final int exactCapacity;
    private final int overflowCapacity;

    @Autowired
    public AuthAbuseGuard(Policy policy) { this(policy, Clock.systemUTC()); }

    AuthAbuseGuard(Policy policy, Clock clock) {
        this.policy = policy;
        this.clock = clock;
        int perPartition = policy.maxKeys() / PARTITIONS;
        overflowCapacity = Math.max(1, perPartition / 4);
        exactCapacity = perPartition - overflowCapacity;
    }

    public void checkIp(Operation operation, String address) {
        int limit = switch (operation) {
            case LOGIN -> policy.loginPerIp();
            case RESET_REQUEST -> policy.resetRequestsPerIp();
            case OTP -> policy.otpPerIp();
            case RESET_COMPLETE -> policy.resetCompletionsPerIp();
        };
        hit(new Budget(operation, Scope.IP), address, limit,
                policy.ipWindow());
    }

    public void checkRecoveryAccount(Operation operation, String identifier) {
        if (operation == Operation.RESET_COMPLETE) {
            hit(new Budget(operation, Scope.ACCOUNT), identifier,
                    policy.resetCompletionsPerAccount(), policy.resetCompletionWindow());
            return;
        }
        if (operation != Operation.OTP && operation != Operation.RESET_REQUEST) {
            throw new IllegalArgumentException("Unsupported recovery operation");
        }
        boolean otp = operation == Operation.OTP;
        hit(new Budget(operation, Scope.ACCOUNT), identifier, otp ? policy.otpPerAccount() : policy.resetRequestsPerAccount(),
                otp ? policy.otpWindow() : policy.resetRequestWindow());
    }

    public synchronized void recoveryDeliveryFailed() {
        log("recovery_delivery_failed", new Budget(Operation.RESET_REQUEST, Scope.ACCOUNT), "delivery_unavailable");
    }

    private synchronized void hit(Budget key, String subject, int limit, Duration window) {
        long now = clock.millis();
        Counter counter = counter(key, subject, now);
        if (counter.expires.size() >= limit) throw reject(key, "limit", counter.expires.getFirst() - now);
        counter.expires.addLast(now + window.toMillis());
    }

    public LoginAttempt beginLogin(String account) {
        return reserveLogin(new Budget(Operation.LOGIN, Scope.ACCOUNT), account);
    }

    public LoginAttempt beginLoginIdentifier(String identifier) {
        return reserveLogin(new Budget(Operation.LOGIN, Scope.IDENTIFIER), submittedKey(identifier));
    }

    public synchronized String submittedKey(String identifier) {
        byte[] hash = overflowHash.doFinal(identifier.getBytes(StandardCharsets.UTF_8));
        return java.util.HexFormat.of().formatHex(hash);
    }

    private synchronized LoginAttempt reserveLogin(Budget key, String subject) {
        long now = clock.millis();
        Counter counter = counter(key, subject, now);
        if (counter == null) return new LoginAttempt(key, null);
        if (counter.expires.size() >= policy.loginFailures()) {
            throw reject(key, "limit", Math.max(counter.expires.getFirst(), counter.blockedUntil) - now);
        }
        if (counter.blockedUntil > now) throw reject(key, "backoff", counter.blockedUntil - now);
        if (counter.expires.size() + counter.inFlight >= policy.loginFailures()) {
            throw reject(key, "in_flight", 1000);
        }
        counter.inFlight++;
        return new LoginAttempt(key, counter);
    }

    public final class LoginAttempt implements AutoCloseable {
        private final Budget key;
        private final Counter counter;
        private boolean closed;
        private LoginAttempt(Budget key, Counter counter) { this.key = key; this.counter = counter; }

        public void failed() { finish(false, true); }
        public void succeeded() { finish(true, false); }
        @Override public void close() { finish(false, false); }

        private void finish(boolean success, boolean failure) {
            if (counter == null) return;
            synchronized (AuthAbuseGuard.this) {
                if (closed) return;
                closed = true;
                counter.inFlight--;
                long now = clock.millis();
                prune(counter, now);
                if (success && !counter.shared) {
                    counter.expires.clear();
                    counter.blockedUntil = 0;
                } else if (failure) {
                    counter.expires.addLast(now + policy.loginWindow().toMillis());
                    int failures = counter.expires.size();
                    if (failures >= policy.backoffAfter()) {
                        long delay = policy.initialBackoff().toMillis();
                        long cap = policy.maxBackoff().toMillis();
                        for (int i = policy.backoffAfter(); i < failures && delay < cap; i++) {
                            delay += Math.min(delay, cap - delay);
                        }
                        counter.blockedUntil = now + Math.min(delay, cap);
                    }
                    log("failed_authentication", key, "credentials");
                }
            }
        }
    }

    private Counter counter(Budget key, String subject, long now) {
        Partition partition = partitions.computeIfAbsent(key, unused -> new Partition());
        if (now >= partition.nextSweep) {
            partition.exact.values().removeIf(counter -> expired(counter, now));
            partition.overflow.values().removeIf(counter -> expired(counter, now));
            partition.nextSweep = now + 1_000;
        }
        Counter existing = partition.exact.get(subject);
        if (existing != null) {
            prune(existing, now);
            return existing;
        }
        if (key.scope() == Scope.IDENTIFIER) {
            // An unverified identifier flood cannot deny a new login solely through this optional budget.
            if (partition.exact.size() >= exactCapacity + overflowCapacity) {
                log("authentication_capacity", key, "ip_and_account_only");
                return null;
            }
            return partition.exact.computeIfAbsent(subject, unused -> new Counter(false));
        }
        if (partition.overflow.isEmpty() && partition.exact.size() < exactCapacity) {
            return partition.exact.computeIfAbsent(subject, unused -> new Counter(false));
        }
        int bucket = Math.floorMod(ByteBuffer.wrap(overflowHash.doFinal(subject.getBytes(StandardCharsets.UTF_8)))
                .getInt(), overflowCapacity);
        Counter shared = partition.overflow.get(bucket);
        if (shared != null && !expired(shared, now)) return shared;
        if (partition.exact.size() >= exactCapacity) {
            log("authentication_capacity", key, "overflow");
            return partition.overflow.computeIfAbsent(bucket, unused -> new Counter(true));
        }
        Counter counter = new Counter(false);
        partition.exact.put(subject, counter);
        return counter;
    }

    private static boolean expired(Counter counter, long now) {
        prune(counter, now);
        return counter.inFlight == 0 && counter.expires.isEmpty() && counter.blockedUntil <= now;
    }

    private static Mac newOverflowHash() {
        try {
            var generator = KeyGenerator.getInstance("HmacSHA256");
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(generator.generateKey());
            return mac;
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("Cannot initialize authentication limiter", ex);
        }
    }

    private static void prune(Counter counter, long now) {
        while (!counter.expires.isEmpty() && counter.expires.getFirst() <= now) {
            counter.expires.removeFirst();
        }
    }

    private Throttled reject(Budget key, String reason, long millis) {
        log("authentication_throttled", key, reason);
        return new Throttled(Math.max(1, (millis + 999) / 1000));
    }

    private void log(String event, Budget key, String reason) {
        String category = event + key.operation() + key.scope() + reason;
        long now = clock.millis();
        if (now >= lastLog.getOrDefault(category, Long.MIN_VALUE)) {
            lastLog.put(category, now + policy.logInterval().toMillis());
            LOG.atWarn().addKeyValue("event", event).addKeyValue("operation", key.operation())
                    .addKeyValue("scope", key.scope()).addKeyValue("reason", reason)
                    .log("Authentication abuse control");
        }
    }
}
