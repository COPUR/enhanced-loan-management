package com.loanmanagement.marketplace.infrastructure.adapter.in.web.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.authentication.AuthenticationServiceException;
import org.springframework.security.authentication.InsufficientAuthenticationException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.BadJwtException;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.security.oauth2.server.resource.InvalidBearerTokenException;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter;
import org.springframework.security.oauth2.server.resource.web.BearerTokenResolver;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

public class DpopProofValidationFilter extends OncePerRequestFilter {

    private final BearerTokenResolver tokenResolver;
    private final JwtDecoder jwtDecoder;
    private final JwtAuthenticationConverter jwtAuthenticationConverter;
    private final DpopProofValidator dpopProofValidator;
    private final AuthenticationEntryPoint authenticationEntryPoint;

    public DpopProofValidationFilter(
            DpopProofValidator dpopProofValidator,
            AuthenticationEntryPoint authenticationEntryPoint) {
        this(
                new DpopAwareBearerTokenResolver(),
                token -> {
                    throw new BadJwtException("No JwtDecoder configured");
                },
                new JwtAuthenticationConverter(),
                dpopProofValidator,
                authenticationEntryPoint);
    }

    public DpopProofValidationFilter(
            BearerTokenResolver tokenResolver,
            JwtDecoder jwtDecoder,
            JwtAuthenticationConverter jwtAuthenticationConverter,
            DpopProofValidator dpopProofValidator,
            AuthenticationEntryPoint authenticationEntryPoint) {
        this.tokenResolver = Objects.requireNonNull(tokenResolver, "tokenResolver must not be null");
        this.jwtDecoder = Objects.requireNonNull(jwtDecoder, "jwtDecoder must not be null");
        this.jwtAuthenticationConverter = Objects.requireNonNull(
                jwtAuthenticationConverter, "jwtAuthenticationConverter must not be null");
        this.dpopProofValidator = Objects.requireNonNull(dpopProofValidator, "dpopProofValidator must not be null");
        this.authenticationEntryPoint = Objects.requireNonNull(
                authenticationEntryPoint, "authenticationEntryPoint must not be null");
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain) throws ServletException, IOException {
        try {
            String rawToken = tokenResolver.resolve(request);
            if (rawToken != null) {
                Jwt jwt = decodeJwt(rawToken);
                List<String> dpopHeaders = Collections.list(request.getHeaders("DPoP"));
                if (dpopHeaders.size() != 1 || dpopHeaders.getFirst().isBlank()) {
                    throw new InsufficientAuthenticationException("Missing or duplicate DPoP proof header");
                }
                String normalizedUri = normalizeRequestUri(request);
                dpopProofValidator.validate(dpopHeaders.getFirst(), request.getMethod(), normalizedUri, jwt);

                AbstractAuthenticationToken authentication = jwtAuthenticationConverter.convert(jwt);
                SecurityContext context = SecurityContextHolder.createEmptyContext();
                context.setAuthentication(authentication);
                SecurityContextHolder.setContext(context);
            }
        } catch (AuthenticationException ex) {
            SecurityContextHolder.clearContext();
            authenticationEntryPoint.commence(request, response, ex);
            return;
        }
        filterChain.doFilter(request, response);
    }

    private Jwt decodeJwt(String rawToken) {
        try {
            return jwtDecoder.decode(rawToken);
        } catch (BadJwtException ex) {
            throw new InvalidBearerTokenException(ex.getMessage(), ex);
        } catch (JwtException ex) {
            throw new AuthenticationServiceException(ex.getMessage(), ex);
        }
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
