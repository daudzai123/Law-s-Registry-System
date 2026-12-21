package com.mcit.security;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties("lawmis.session")
public record SessionPolicy(
        @DefaultValue("https://lawmis") String issuer,
        @DefaultValue("lawmis-api") String audience,
        @DefaultValue("15m") Duration accessLifetime,
        @DefaultValue("7d") Duration refreshLifetime,
        @DefaultValue("5s") Duration refreshOverlap,
        @DefaultValue("true") boolean secureCookies,
        @DefaultValue("https://localhost") String browserOrigin,
        @DefaultValue("10m") Duration resetLifetime) {
    public SessionPolicy {
        if (resetLifetime.toSeconds() < 1 || resetLifetime.compareTo(Duration.ofMinutes(15)) > 0
                || issuer.isBlank() || audience.isBlank() || accessLifetime.toSeconds() < 1
                || refreshLifetime.compareTo(accessLifetime) < 0 || refreshOverlap.isNegative()
                || refreshOverlap.compareTo(Duration.ofSeconds(10)) > 0
                || !(secureCookies ? browserOrigin.matches("https://[a-zA-Z0-9.-]+(:[0-9]+)?")
                     : browserOrigin.matches("http://(localhost|127\\.0\\.0\\.1)(:[0-9]+)?"))) {
            throw new IllegalArgumentException("Invalid LAWMIS session configuration");
        }
    }
}
