package com.mcit.config;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.CommandLineRunner;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.type.filter.AssignableTypeFilter;
import org.springframework.mock.env.MockEnvironment;

import static org.junit.jupiter.api.Assertions.*;

class StartupConfigurationTest {
    @Test
    void serverRequiresAnExplicitDatabaseAndExactlyOneEnvironmentProfile() {
        var environment = new MockEnvironment();
        assertThrows(IllegalStateException.class, () -> StartupConfiguration.validate(environment));
        environment.setActiveProfiles("local", "server");
        assertThrows(IllegalStateException.class, () -> StartupConfiguration.validate(environment));
        environment.setActiveProfiles("server");
        assertThrows(IllegalStateException.class, () -> StartupConfiguration.validate(environment));
        environment.setProperty("spring.datasource.url", "jdbc:postgresql://127.0.0.1:1/test");
        assertThrows(IllegalStateException.class, () -> StartupConfiguration.validate(environment));
        environment.setProperty("spring.datasource.username", "test-user");
        assertThrows(IllegalStateException.class, () -> StartupConfiguration.validate(environment));
        environment.setProperty("spring.datasource.password", "test-only");
        assertDoesNotThrow(() -> StartupConfiguration.validate(environment));
    }

    @Test
    void serverHasNoStaffProvisioningRunner() {
        var environment = new MockEnvironment();
        environment.setActiveProfiles("server");
        var scanner = new ClassPathScanningCandidateComponentProvider(false, environment);
        scanner.addIncludeFilter(new AssignableTypeFilter(CommandLineRunner.class));
        scanner.addIncludeFilter(new AssignableTypeFilter(ApplicationRunner.class));
        assertTrue(scanner.findCandidateComponents("com.mcit").stream()
                .map(BeanDefinition::getBeanClassName).toList().isEmpty());
    }
}
