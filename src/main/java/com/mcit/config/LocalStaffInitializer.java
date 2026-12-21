package com.mcit.config;

import com.mcit.entity.User;
import com.mcit.enums.Role;
import com.mcit.repo.UserRepository;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.CommandLineRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;

@Component
@Profile("local & !server")
@ConditionalOnProperty(name = "lawmis.local.seed.enabled", havingValue = "true")
public class LocalStaffInitializer implements CommandLineRunner {
    private final UserRepository users;
    private final PasswordEncoder encoder;
    private final String databaseUrl;
    private final String username;
    private final String email;
    private final String password;

    public LocalStaffInitializer(UserRepository users, PasswordEncoder encoder,
            @Value("${spring.datasource.url}") String databaseUrl,
            @Value("${LAWMIS_LOCAL_SEED_USERNAME:}") String username,
            @Value("${LAWMIS_LOCAL_SEED_EMAIL:}") String email,
            @Value("${LAWMIS_LOCAL_SEED_PASSWORD:}") String password) {
        this.users = users;
        this.encoder = encoder;
        this.databaseUrl = databaseUrl;
        this.username = username;
        this.email = email;
        this.password = password;
    }

    @Override
    public void run(String... args) {
        if (!databaseUrl.matches("jdbc:postgresql://(?:localhost|127\\.0\\.0\\.1|\\[::1\\])(?::[0-9]+)?/[^/?#]+")) {
            throw new IllegalStateException("Local staff setup requires a direct loopback PostgreSQL URL.");
        }
        if (username.isBlank() || email.isBlank() || password.isBlank()) {
            throw new IllegalStateException("Set the local staff username, email, and password in .env.local.");
        }
        if (users.existsByUsername(username) || users.existsByEmail(email)) {
            return;
        }

        var account = new User();
        account.setUsername(username);
        account.setEmail(email);
        account.setPassword(encoder.encode(password));
        account.setFirstname("Local");
        account.setLastname("Administrator");
        account.setRole(Role.ROLE_ADMIN);
        account.setIsActive(true);
        account.setProfileImage("profileImages/default.png");
        users.save(account);
    }
}
