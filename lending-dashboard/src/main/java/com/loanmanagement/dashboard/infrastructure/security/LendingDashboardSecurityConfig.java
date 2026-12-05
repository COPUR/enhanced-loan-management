package com.loanmanagement.dashboard.infrastructure.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.nimbusds.jose.jwk.source.JWKSource;
import com.nimbusds.jose.jwk.source.JWKSourceBuilder;
import com.nimbusds.jose.proc.SecurityContext;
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
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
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
@EnableWebSecurity
@EnableMethodSecurity
public class LendingDashboardSecurityConfig {

    public static final String STRICT_CSP =
            "default-src 'none'; script-src 'self'; style-src 'self'; connect-src 'self'; "
                    + "img-src 'self'; object-src 'none'; frame-ancestors 'none'; base-uri 'none'; form-action 'self'";

    @Bean
    @Order(1)
    public SecurityFilterChain lendingDashboardSecurityFilterChain(
            HttpSecurity http,
            ObjectMapper objectMapper,
            ObjectProvider<JWKSource<SecurityContext>> jwkSourceProvider,
            ObjectProvider<Clock> clockProvider,
            @Value("${lending.dashboard.security.issuer:https://auth.fintechbankx.internal}") String expectedIssuer,
            @Value("${lending.dashboard.security.audience:https://api.fintechbankx.internal}") String expectedAudience,
            @Value("${lending.dashboard.security.jwks-uri:}") String jwksUri) throws Exception {
        JWKSource<SecurityContext> jwkSource = resolveJwkSource(jwkSourceProvider.getIfAvailable(), jwksUri);
        Clock clock = clockProvider.getIfAvailable(Clock::systemUTC);
        Fapi2DpopDashboardFilter fapiFilter = new Fapi2DpopDashboardFilter(
                objectMapper,
                jwkSource,
                expectedIssuer,
                expectedAudience,
                clock);
        return http
                .securityMatcher("/api/v1/lend/**", "/api/v1/wallets", "/api/v1/loans")
                .csrf(AbstractHttpConfigurer::disable)
                .sessionManagement(sm -> sm.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .headers(headers -> headers
                        .contentSecurityPolicy(csp -> csp.policyDirectives(STRICT_CSP))
                        .frameOptions(HeadersConfigurer.FrameOptionsConfig::deny)
                        .contentTypeOptions(Customizer.withDefaults())
                        .referrerPolicy(ref -> ref.policy(ReferrerPolicyHeaderWriter.ReferrerPolicy.NO_REFERRER))
                        .cacheControl(HeadersConfigurer.CacheControlConfig::disable)
                        .addHeaderWriter(new StaticHeadersWriter("Cache-Control", "no-store")))
                .authorizeHttpRequests(auth -> auth.anyRequest().authenticated())
                .exceptionHandling(eh -> eh
                        .authenticationEntryPoint((req, res, ex) -> {
                            ProblemDetail pd = ProblemDetail.forStatusAndDetail(HttpStatus.UNAUTHORIZED, ex.getMessage());
                            pd.setTitle("UNAUTHORIZED");
                            pd.setProperty("code", "UNAUTHORIZED");
                            res.setStatus(HttpStatus.UNAUTHORIZED.value());
                            res.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
                            applySecurityHeaders(res);
                            objectMapper.writeValue(res.getOutputStream(), pd);
                        })
                        .accessDeniedHandler((req, res, ex) -> {
                            ProblemDetail pd = ProblemDetail.forStatusAndDetail(HttpStatus.FORBIDDEN, ex.getMessage());
                            pd.setTitle("FORBIDDEN");
                            pd.setProperty("code", "FORBIDDEN");
                            res.setStatus(HttpStatus.FORBIDDEN.value());
                            res.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
                            applySecurityHeaders(res);
                            objectMapper.writeValue(res.getOutputStream(), pd);
                        }))
                .addFilterBefore(fapiFilter, UsernamePasswordAuthenticationFilter.class)
                .build();
    }

    private static void applySecurityHeaders(jakarta.servlet.http.HttpServletResponse res) {
        res.setHeader("Content-Security-Policy", STRICT_CSP);
        res.setHeader("X-Frame-Options", "DENY");
        res.setHeader("X-Content-Type-Options", "nosniff");
        res.setHeader("Referrer-Policy", "no-referrer");
        res.setHeader("Cache-Control", "no-store");
    }

    private static JWKSource<SecurityContext> resolveJwkSource(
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
        return (selector, context) -> List.of();
    }
}
