package com.loanmanagement.runtime.config;

import tools.jackson.databind.ObjectMapper;
import com.loanmanagement.dashboard.infrastructure.security.Fapi2DpopDashboardFilter;
import com.loanmanagement.dashboard.infrastructure.security.LendingDashboardSecurityConfig;
import com.nimbusds.jose.jwk.source.JWKSource;
import com.nimbusds.jose.jwk.source.JWKSourceBuilder;
import com.nimbusds.jose.proc.SecurityContext;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.annotation.web.configurers.HeadersConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.security.web.header.writers.ReferrerPolicyHeaderWriter;
import org.springframework.security.web.header.writers.StaticHeadersWriter;

import java.net.MalformedURLException;
import java.net.URI;
import java.time.Clock;
import java.util.List;

@Configuration
@EnableMethodSecurity
public class LendingRuntimeSecurityConfig {

    @Bean
    @Order(2)
    public SecurityFilterChain lendingRuntimeApiFilterChain(
            HttpSecurity http,
            ObjectMapper objectMapper,
            ObjectProvider<JWKSource<SecurityContext>> jwkSourceProvider,
            ObjectProvider<Clock> clockProvider,
            @Value("${lending.dashboard.security.issuer}") String expectedIssuer,
            @Value("${lending.dashboard.security.audience}") String expectedAudience,
            @Value("${lending.dashboard.security.jwks-uri:}") String jwksUri) throws Exception {
        JWKSource<SecurityContext> jwkSource = resolveJwkSource(jwkSourceProvider.getIfAvailable(), jwksUri);
        Clock clock = clockProvider.getIfAvailable(Clock::systemUTC);
        Fapi2DpopDashboardFilter fapiFilter = new Fapi2DpopDashboardFilter(
                objectMapper, jwkSource, expectedIssuer, expectedAudience, clock);

        return http
                .securityMatcher("/api/v1/**")
                .csrf(AbstractHttpConfigurer::disable)
                .sessionManagement(sm -> sm.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .headers(headers -> headers
                        .contentSecurityPolicy(csp -> csp.policyDirectives(LendingDashboardSecurityConfig.STRICT_CSP))
                        .frameOptions(HeadersConfigurer.FrameOptionsConfig::deny)
                        .contentTypeOptions(Customizer.withDefaults())
                        .referrerPolicy(ref -> ref.policy(ReferrerPolicyHeaderWriter.ReferrerPolicy.NO_REFERRER))
                        .cacheControl(HeadersConfigurer.CacheControlConfig::disable)
                        .addHeaderWriter(new StaticHeadersWriter("Cache-Control", "no-store")))
                .authorizeHttpRequests(auth -> auth.anyRequest().authenticated())
                .exceptionHandling(eh -> eh
                        .authenticationEntryPoint((req, res, ex) -> writeProblem(res, objectMapper, HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", ex.getMessage()))
                        .accessDeniedHandler((req, res, ex) -> writeProblem(res, objectMapper, HttpStatus.FORBIDDEN, "FORBIDDEN", ex.getMessage())))
                .addFilterBefore(fapiFilter, UsernamePasswordAuthenticationFilter.class)
                .build();
    }

    @Bean
    public com.fasterxml.jackson.databind.ObjectMapper jackson2ObjectMapper() {
        return new com.fasterxml.jackson.databind.ObjectMapper()
                .registerModule(new com.fasterxml.jackson.datatype.jsr310.JavaTimeModule())
                .disable(com.fasterxml.jackson.databind.SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    }

    @Bean
    @Order(3)
    public SecurityFilterChain lendingRuntimePublicFilterChain(HttpSecurity http) throws Exception {
        return http
                .csrf(AbstractHttpConfigurer::disable)
                .sessionManagement(sm -> sm.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .headers(headers -> headers
                        .contentSecurityPolicy(csp -> csp.policyDirectives(LendingDashboardSecurityConfig.STRICT_CSP))
                        .frameOptions(HeadersConfigurer.FrameOptionsConfig::deny)
                        .contentTypeOptions(Customizer.withDefaults())
                        .referrerPolicy(ref -> ref.policy(ReferrerPolicyHeaderWriter.ReferrerPolicy.NO_REFERRER))
                        .cacheControl(HeadersConfigurer.CacheControlConfig::disable)
                        .addHeaderWriter(new StaticHeadersWriter("Cache-Control", "no-store")))
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers(
                                "/", "/index.html", "/favicon.svg", "/tokens.css", "/styles.css", "/js/**",
                                "/health", "/actuator/health", "/actuator/info",
                                "/.well-known/openid-configuration", "/jwks.json", "/oauth2/token")
                        .permitAll()
                        .anyRequest().denyAll())
                .build();
    }

    public static JWKSource<SecurityContext> resolveJwkSource(
            JWKSource<SecurityContext> customSource,
            String jwksUri) {
        if (customSource != null) {
            return customSource;
        }
        if (jwksUri != null && !jwksUri.isBlank()) {
            try {
                return JWKSourceBuilder.<SecurityContext>create(URI.create(jwksUri.trim()).toURL()).build();
            } catch (MalformedURLException | IllegalArgumentException ex) {
                throw new IllegalArgumentException("Invalid lending.dashboard.security.jwks-uri: " + jwksUri, ex);
            }
        }
        return (selector, ctx) -> List.of();
    }

    private static void writeProblem(
            HttpServletResponse res,
            ObjectMapper objectMapper,
            HttpStatus status,
            String code,
            String detail) throws java.io.IOException {
        ProblemDetail pd = ProblemDetail.forStatusAndDetail(status, detail);
        pd.setTitle(code);
        pd.setProperty("code", code);
        res.setStatus(status.value());
        res.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        res.setHeader("Content-Security-Policy", LendingDashboardSecurityConfig.STRICT_CSP);
        res.setHeader("X-Frame-Options", "DENY");
        res.setHeader("X-Content-Type-Options", "nosniff");
        res.setHeader("Referrer-Policy", "no-referrer");
        res.setHeader("Cache-Control", "no-store");
        objectMapper.writeValue(res.getOutputStream(), pd);
    }
}
