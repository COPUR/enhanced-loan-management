package com.loanmanagement.marketplace.infrastructure.adapter.in.web.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.security.authentication.InsufficientAuthenticationException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

public class DpopProofValidationFilter extends OncePerRequestFilter {

    private final DpopProofValidator dpopProofValidator;
    private final AuthenticationEntryPoint authenticationEntryPoint;

    public DpopProofValidationFilter(
            DpopProofValidator dpopProofValidator,
            AuthenticationEntryPoint authenticationEntryPoint) {
        this.dpopProofValidator = Objects.requireNonNull(dpopProofValidator, "dpopProofValidator must not be null");
        this.authenticationEntryPoint = Objects.requireNonNull(authenticationEntryPoint, "authenticationEntryPoint must not be null");
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain) throws ServletException, IOException {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication instanceof JwtAuthenticationToken jwtAuth) {
            try {
                List<String> dpopHeaders = Collections.list(request.getHeaders("DPoP"));
                if (dpopHeaders.size() != 1 || dpopHeaders.getFirst().isBlank()) {
                    throw new InsufficientAuthenticationException("Missing or duplicate DPoP proof header");
                }
                String normalizedUri = normalizeRequestUri(request);
                dpopProofValidator.validate(dpopHeaders.getFirst(), request.getMethod(), normalizedUri, jwtAuth.getToken());
            } catch (AuthenticationException ex) {
                SecurityContextHolder.clearContext();
                authenticationEntryPoint.commence(request, response, ex);
                return;
            }
        }
        filterChain.doFilter(request, response);
    }

    static String normalizeRequestUri(HttpServletRequest request) {
        String scheme = request.getScheme();
        String host = request.getServerName();
        int port = request.getServerPort();
        boolean defaultPort = ("http".equalsIgnoreCase(scheme) && port == 80)
                || ("https".equalsIgnoreCase(scheme) && port == 443);
        String authority = defaultPort || port <= 0 ? host : host + ":" + port;
        return scheme + "://" + authority + request.getRequestURI();
    }
}
