package com.mcit.security;

import com.mcit.service.MyUserDetailService;
import com.mcit.jwt.JwtUtilityClass;
import jakarta.servlet.DispatcherType;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.modelmapper.ModelMapper;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Lazy;
import org.springframework.http.HttpMethod;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.AuthenticationProvider;
import org.springframework.security.authentication.dao.DaoAuthenticationProvider;
import org.springframework.security.config.annotation.authentication.configuration.AuthenticationConfiguration;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.security.web.util.matcher.AndRequestMatcher;
import org.springframework.security.web.util.matcher.DispatcherTypeRequestMatcher;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.filter.CorsFilter;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

import java.util.List;

@Configuration
@EnableWebSecurity
@EnableConfigurationProperties(SessionPolicy.class)
public class SecurityConfiguration {

    private final MyUserDetailService userDetailService;

    public SecurityConfiguration(@Lazy MyUserDetailService userDetailService) {
        this.userDetailService = userDetailService;
    }

    /* -------------------- Common Beans -------------------- */

    @Bean
    public ModelMapper modelMapper() {
        return new ModelMapper();
    }

    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    @Bean
    public AuthenticationManager authenticationManager(AuthenticationConfiguration config)
            throws Exception {
        return config.getAuthenticationManager();
    }

    @Bean
    public UserDetailsService userDetailsService() {
        return userDetailService;
    }

    @Bean
    public AuthenticationProvider authenticationProvider() {
        DaoAuthenticationProvider provider = new DaoAuthenticationProvider();
        provider.setUserDetailsService(userDetailService);
        provider.setPasswordEncoder(passwordEncoder());
        return provider;
    }

    /* -------------------- Security Filter Chain -------------------- */

    @Bean
    public SecurityFilterChain securityFilterChain(HttpSecurity http, AuthAbuseGuard abuseGuard, SessionPolicy policy,
            JwtUtilityClass jwt, AuthSessions sessions,
            @Value("${lawmis.auth-abuse.trusted-proxies:}") String trustedProxies) throws Exception {
        return http
                .csrf(AbstractHttpConfigurer::disable)
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .logout(AbstractHttpConfigurer::disable)
                .exceptionHandling(errors -> errors.authenticationEntryPoint(
                        (request, response, failure) -> response.setStatus(401)))
                .cors(cors -> cors.configurationSource(corsConfigurationSource(policy)))
                .authenticationProvider(authenticationProvider())

                .authorizeHttpRequests(registry -> {
                    // The initial request authenticates and authorizes the SSE connection.
                    // Completion can run after the restore revokes every session.
                    registry.requestMatchers(new AndRequestMatcher(
                            new DispatcherTypeRequestMatcher(DispatcherType.ASYNC),
                            PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.GET,
                                    "/api/backup/restore-progress/{id}/stream"))).permitAll();

                    // ✅ allow CORS preflight
                    registry.requestMatchers(HttpMethod.OPTIONS, "/**").permitAll();
                    registry.requestMatchers(HttpMethod.POST, "/api/session/refresh",
                            "/api/session/logout", "/api/auth/logout").permitAll();
                    registry.requestMatchers(HttpMethod.GET, "/api/laws/download_attachment/**", "/api/laws/view_attachment/**")
                            .permitAll();
                    

                    // ✅ public endpoints
                    registry.requestMatchers(
                            "/home",
                            "/api/auth/authenticate",
                            "/api/auth/verify-email",
                            "/api/laws/public",
                            "/api/laws/public/**",
                            "/swagger-ui/**",
                            "/swagger-ui.html",
                            "/swagger-ui/index.html",
                            "/v3/api-docs/**",
                            "/v3/api-docs.yaml",
                            "/webjars/**"
                    ).permitAll();

                    // ✅ static frontend files (if any)
                    registry.requestMatchers(
                            "/", "/index.html", "/static/**", "/assets/**", "/favicon.ico"
                    ).permitAll();

                    // 🔐 secure all remaining API endpoints
                    registry.requestMatchers(HttpMethod.POST, "/api/users/validate-otp-code",
                            "/api/users/reset-password", "/api/users/forgot-password").authenticated();
                    registry.requestMatchers(HttpMethod.PUT, "/api/users/change-password").authenticated();
                    registry.requestMatchers("/api/auth/register", "/api/auth/*/toggle-active",
                            "/api/users", "/api/users/**", "/api/backup", "/api/backup/**",
                            "/api/activity-log", "/api/activity-log/**",
                            "/api/public-analytics", "/api/public-analytics/**").hasRole("ADMIN");
                    registry.requestMatchers("/api/laws", "/api/laws/**").hasAnyRole("ADMIN", "LAW_MANAGER");
                    registry.requestMatchers("/api/**").authenticated();

                    // allow anything else
                    registry.anyRequest().permitAll();
                })

                .formLogin(AbstractHttpConfigurer::disable)
                .addFilterAfter(new SessionCsrfFilter(policy), CorsFilter.class)
                .addFilterAfter(new AuthAbuseFilter(abuseGuard, trustedProxies), SessionCsrfFilter.class)
                .addFilterBefore(new JwtAuthenticationFilter(jwt, sessions), UsernamePasswordAuthenticationFilter.class)
                .build();
    }

    /* -------------------- CORS Configuration -------------------- */

    @Bean
    public CorsConfigurationSource corsConfigurationSource(SessionPolicy policy) {
        CorsConfiguration configuration = new CorsConfiguration();

        var allowedOrigins = new java.util.ArrayList<>(List.of(
                "http://localhost:3000",
                "https://localhost:3000",
                "http://103.132.98.195:3000",
                "https://103.132.98.195:3000",
                "http://103.132.98.195"

        ));
        allowedOrigins.add(policy.browserOrigin());
        String publicOrigin = System.getenv("LAWMIS_PUBLIC_ORIGIN");
        if (publicOrigin != null && !publicOrigin.isBlank()) {
            allowedOrigins.add(publicOrigin);
        }
        configuration.setAllowedOrigins(allowedOrigins);

        configuration.setAllowedMethods(
                List.of("GET", "POST", "PUT", "PATCH", "DELETE", "OPTIONS")
        );
        configuration.setAllowedHeaders(List.of("*"));
        configuration.setAllowCredentials(true);
        configuration.addExposedHeader("Retry-After");
        configuration.setMaxAge(3600L);

        UrlBasedCorsConfigurationSource source =
                new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/**", configuration);
        return source;
    }
}
