package com.loanmanagement.bnpl.infrastructure.security;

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
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;

import java.net.MalformedURLException;
import java.net.URI;
import java.time.Clock;
import java.util.List;

@Configuration
@EnableWebSecurity
@EnableMethodSecurity
public class BnplSecurityConfig {

    @Bean
    @Order(10)
    public SecurityFilterChain bnplSecurityFilterChain(
            HttpSecurity http,
            ObjectMapper objectMapper,
            ObjectProvider<JWKSource<SecurityContext>> jwkSourceProvider,
            ObjectProvider<Clock> clockProvider,
            @Value("${bnpl.security.issuer:https://auth.fintechbankx.internal}") String expectedIssuer,
            @Value("${bnpl.security.audience:https://api.fintechbankx.internal}") String expectedAudience,
            @Value("${bnpl.security.jwks-uri:}") String jwksUri) throws Exception {
        JWKSource<SecurityContext> jwkSource = resolveJwkSource(jwkSourceProvider.getIfAvailable(), jwksUri);
        Clock clock = clockProvider.getIfAvailable(Clock::systemUTC);
        Fapi2DpopAuthenticationFilter fapiFilter = new Fapi2DpopAuthenticationFilter(
                objectMapper,
                jwkSource,
                expectedIssuer,
                expectedAudience,
                clock);
        return http
                .securityMatcher("/api/v1/bnpl/**")
                .csrf(AbstractHttpConfigurer::disable)
                .sessionManagement(sm -> sm.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> auth.anyRequest().authenticated())
                .exceptionHandling(eh -> eh
                        .authenticationEntryPoint((req, res, ex) -> {
                            ProblemDetail pd = ProblemDetail.forStatusAndDetail(HttpStatus.UNAUTHORIZED, ex.getMessage());
                            pd.setTitle("UNAUTHORIZED");
                            pd.setProperty("code", "UNAUTHORIZED");
                            res.setStatus(HttpStatus.UNAUTHORIZED.value());
                            res.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
                            objectMapper.writeValue(res.getOutputStream(), pd);
                        })
                        .accessDeniedHandler((req, res, ex) -> {
                            ProblemDetail pd = ProblemDetail.forStatusAndDetail(HttpStatus.FORBIDDEN, ex.getMessage());
                            pd.setTitle("FORBIDDEN");
                            pd.setProperty("code", "FORBIDDEN");
                            res.setStatus(HttpStatus.FORBIDDEN.value());
                            res.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
                            objectMapper.writeValue(res.getOutputStream(), pd);
                        }))
                .addFilterBefore(fapiFilter, UsernamePasswordAuthenticationFilter.class)
                .build();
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
                throw new IllegalArgumentException("Invalid bnpl.security.jwks-uri: " + jwksUri, ex);
            }
        }
        // Fail closed when no verification keys are configured.
        return (selector, context) -> List.of();
    }
}
