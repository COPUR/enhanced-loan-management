package com.loanmanagement.marketplace.infrastructure.adapter.in.web.security;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpHeaders;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.oauth2.server.resource.BearerTokenErrors;
import org.springframework.security.oauth2.server.resource.web.BearerTokenResolver;

import java.util.Collections;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class DpopAwareBearerTokenResolver implements BearerTokenResolver {

    private static final Pattern AUTH_SCHEME_PATTERN = Pattern.compile(
            "^(?i)(DPoP|Bearer)\\s+([A-Za-z0-9\\-._~+/]+=*)$");

    @Override
    public String resolve(HttpServletRequest request) {
        List<String> headers = Collections.list(request.getHeaders(HttpHeaders.AUTHORIZATION));
        if (headers.isEmpty()) {
            return null;
        }
        if (headers.size() > 1) {
            throw new OAuth2AuthenticationException(
                    BearerTokenErrors.invalidRequest("Found multiple Authorization headers"));
        }
        String raw = headers.getFirst();
        if (raw == null || raw.isBlank()) {
            return null;
        }
        Matcher matcher = AUTH_SCHEME_PATTERN.matcher(raw.trim());
        if (!matcher.matches()) {
            throw new OAuth2AuthenticationException(
                    BearerTokenErrors.invalidToken("Authorization header must use DPoP or Bearer scheme"));
        }
        return matcher.group(2);
    }
}
