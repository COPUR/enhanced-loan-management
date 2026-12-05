package com.loanmanagement.marketplace.infrastructure.adapter.in.web.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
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
import org.springframework.security.oauth2.jwt.BadJwtException;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter;
import org.springframework.security.oauth2.server.resource.authentication.JwtGrantedAuthoritiesConverter;
import org.springframework.security.oauth2.server.resource.web.authentication.BearerTokenAuthenticationFilter;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.AccessDeniedHandler;

import java.io.IOException;

@Configuration
@EnableWebSecurity
@EnableMethodSecurity
public class LoanMarketplaceSecurityConfig {

    @Bean
    @Order(20)
    public SecurityFilterChain loanMarketplaceSecurityFilterChain(
            HttpSecurity http,
            DpopProofValidator dpopProofValidator,
            JwtAuthenticationConverter jwtAuthenticationConverter,
            AuthenticationEntryPoint marketplaceAuthenticationEntryPoint,
            AccessDeniedHandler marketplaceAccessDeniedHandler) throws Exception {
        DpopProofValidationFilter dpopFilter =
                new DpopProofValidationFilter(dpopProofValidator, marketplaceAuthenticationEntryPoint);
        return http
                .securityMatcher("/api/v1/loan-marketplace/**")
                .csrf(AbstractHttpConfigurer::disable)
                .sessionManagement(sm -> sm.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers("/api/v1/loan-marketplace/**").authenticated()
                        .anyRequest().denyAll())
                .oauth2ResourceServer(oauth2 -> oauth2
                        .bearerTokenResolver(new DpopAwareBearerTokenResolver())
                        .jwt(jwt -> jwt.jwtAuthenticationConverter(jwtAuthenticationConverter))
                        .authenticationEntryPoint(marketplaceAuthenticationEntryPoint)
                        .accessDeniedHandler(marketplaceAccessDeniedHandler))
                .exceptionHandling(ex -> ex
                        .authenticationEntryPoint(marketplaceAuthenticationEntryPoint)
                        .accessDeniedHandler(marketplaceAccessDeniedHandler))
                .addFilterAfter(dpopFilter, BearerTokenAuthenticationFilter.class)
                .build();
    }

    @Bean
    public DpopProofValidator dpopProofValidator() {
        return new DpopProofValidator();
    }

    @Bean
    public JwtAuthenticationConverter loanMarketplaceJwtAuthenticationConverter() {
        JwtGrantedAuthoritiesConverter authoritiesConverter = new JwtGrantedAuthoritiesConverter();
        authoritiesConverter.setAuthorityPrefix("SCOPE_");
        JwtAuthenticationConverter converter = new JwtAuthenticationConverter();
        converter.setJwtGrantedAuthoritiesConverter(authoritiesConverter);
        return converter;
    }

    @Bean
    public AuthenticationEntryPoint marketplaceAuthenticationEntryPoint(
            @Autowired(required = false) ObjectMapper objectMapper) {
        ObjectMapper mapper = objectMapper != null ? objectMapper : new ObjectMapper();
        return (request, response, authException) -> writeProblem(
                response,
                mapper,
                HttpStatus.UNAUTHORIZED,
                "UNAUTHORIZED",
                authException.getMessage() != null ? authException.getMessage() : "Authentication required");
    }

    @Bean
    public AccessDeniedHandler marketplaceAccessDeniedHandler(
            @Autowired(required = false) ObjectMapper objectMapper) {
        ObjectMapper mapper = objectMapper != null ? objectMapper : new ObjectMapper();
        return (request, response, accessDeniedException) -> writeProblem(
                response,
                mapper,
                HttpStatus.FORBIDDEN,
                "FORBIDDEN",
                accessDeniedException.getMessage() != null ? accessDeniedException.getMessage() : "Access denied");
    }

    @Bean
    @ConditionalOnMissingBean(JwtDecoder.class)
    public JwtDecoder failClosedJwtDecoder() {
        return token -> {
            throw new BadJwtException("No OAuth2 JwtDecoder configured for loan-marketplace resource server");
        };
    }

    private static void writeProblem(
            HttpServletResponse response,
            ObjectMapper mapper,
            HttpStatus status,
            String code,
            String detail) throws IOException {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(status, detail);
        problem.setTitle(code);
        problem.setProperty("code", code);
        response.setStatus(status.value());
        response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        mapper.writeValue(response.getWriter(), problem);
    }
}
