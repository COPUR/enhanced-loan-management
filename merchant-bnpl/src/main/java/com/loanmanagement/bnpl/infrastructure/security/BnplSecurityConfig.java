package com.loanmanagement.bnpl.infrastructure.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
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

@Configuration
@EnableWebSecurity
@EnableMethodSecurity
public class BnplSecurityConfig {

    @Bean
    public SecurityFilterChain bnplSecurityFilterChain(HttpSecurity http, ObjectMapper objectMapper) throws Exception {
        Fapi2DpopAuthenticationFilter fapiFilter = new Fapi2DpopAuthenticationFilter(objectMapper);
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
}
