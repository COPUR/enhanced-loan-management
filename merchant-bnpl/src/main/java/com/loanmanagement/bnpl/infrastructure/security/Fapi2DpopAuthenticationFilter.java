package com.loanmanagement.bnpl.infrastructure.security;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class Fapi2DpopAuthenticationFilter extends OncePerRequestFilter {

    private static final Pattern AUTH_HEADER_PATTERN = Pattern.compile("^(DPoP|Bearer)\\s+(\\S+)$");
    private static final Pattern JWS_PATTERN = Pattern.compile("^[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+$");
    private static final Pattern TRACEPARENT_PATTERN = Pattern.compile("^00-[0-9a-f]{32}-[0-9a-f]{16}-[0-9a-f]{2}$");

    private final ObjectMapper objectMapper;

    public Fapi2DpopAuthenticationFilter(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain) throws ServletException, IOException {
        String authHeader = request.getHeader("Authorization");
        if (authHeader == null) {
            writeProblem(response, HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", "Missing Authorization header");
            return;
        }
        Matcher authMatcher = AUTH_HEADER_PATTERN.matcher(authHeader.trim());
        if (!authMatcher.matches()) {
            writeProblem(response, HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", "Invalid Authorization scheme; expected DPoP or Bearer");
            return;
        }

        String dpopHeader = request.getHeader("DPoP");
        if (dpopHeader == null || !JWS_PATTERN.matcher(dpopHeader.trim()).matches()) {
            writeProblem(response, HttpStatus.UNAUTHORIZED, "INVALID_DPOP_PROOF", "Missing or invalid DPoP proof JWS header");
            return;
        }

        String interactionId = request.getHeader("X-FAPI-Interaction-ID");
        String traceparent = request.getHeader("traceparent");
        if (!isValidUuid(interactionId) || traceparent == null || !TRACEPARENT_PATTERN.matcher(traceparent.trim()).matches()) {
            writeProblem(response, HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "X-FAPI-Interaction-ID (UUID) and W3C traceparent headers are required");
            return;
        }

        String token = authMatcher.group(2);
        UsernamePasswordAuthenticationToken authentication = parseAuthentication(token);
        if (authentication == null) {
            writeProblem(response, HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", "Malformed FAPI2 access token");
            return;
        }

        try {
            SecurityContextHolder.getContext().setAuthentication(authentication);
            filterChain.doFilter(request, response);
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    private UsernamePasswordAuthenticationToken parseAuthentication(String token) {
        if (!JWS_PATTERN.matcher(token).matches()) {
            return null;
        }
        try {
            String[] parts = token.split("\\.");
            byte[] decoded = Base64.getUrlDecoder().decode(parts[1]);
            JsonNode claims = objectMapper.readTree(new String(decoded, StandardCharsets.UTF_8));
            String subject = claims.path("sub").asText("");
            String scope = claims.path("scope").asText("");
            if (subject.isBlank()) {
                return null;
            }
            List<SimpleGrantedAuthority> authorities = Arrays.stream(scope.trim().split("\\s+"))
                    .filter(s -> !s.isBlank())
                    .map(s -> new SimpleGrantedAuthority("SCOPE_" + s))
                    .toList();
            return new UsernamePasswordAuthenticationToken(subject, token, authorities);
        } catch (Exception ex) {
            return null;
        }
    }

    private static boolean isValidUuid(String raw) {
        if (raw == null || raw.isBlank()) {
            return false;
        }
        try {
            UUID.fromString(raw.trim());
            return true;
        } catch (IllegalArgumentException ex) {
            return false;
        }
    }

    private void writeProblem(HttpServletResponse response, HttpStatus status, String code, String detail)
            throws IOException {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(status, detail);
        problem.setTitle(code);
        problem.setProperty("code", code);
        response.setStatus(status.value());
        response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        objectMapper.writeValue(response.getOutputStream(), problem);
    }
}
