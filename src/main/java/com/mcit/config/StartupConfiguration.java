package com.mcit.config;

import java.util.Arrays;
import org.springframework.core.env.Environment;
import org.springframework.util.StringUtils;

public final class StartupConfiguration {
    private StartupConfiguration() {}

    public static void validate(Environment environment) {
        var profiles = Arrays.asList(environment.getActiveProfiles());
        boolean local = profiles.contains("local");
        boolean server = profiles.contains("server");
        if (local == server) {
            throw new IllegalStateException("Select exactly one LawMIS profile: local or server.");
        }
        if (server && !StringUtils.hasText(environment.getProperty("spring.datasource.url"))) {
            throw new IllegalStateException("Set SPRING_DATASOURCE_URL to the intended LawMIS database.");
        }
        if (server && !StringUtils.hasText(environment.getProperty("spring.datasource.username"))) {
            throw new IllegalStateException("Set SPRING_DATASOURCE_USERNAME for the LawMIS database.");
        }
        if (!StringUtils.hasText(environment.getProperty("spring.datasource.password"))) {
            throw new IllegalStateException("Set SPRING_DATASOURCE_PASSWORD for the LawMIS database.");
        }
    }
}
