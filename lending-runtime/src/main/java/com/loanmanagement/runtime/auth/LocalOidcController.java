package com.loanmanagement.runtime.auth;

import com.loanmanagement.runtime.auth.LocalOidcIssuerService.LocalAuthException;
import com.loanmanagement.runtime.auth.LocalOidcIssuerService.TokenIssueResult;
import com.loanmanagement.runtime.config.LendingRuntimeProperties;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@ConditionalOnProperty(name = "lend.runtime.auth-mode", havingValue = "local-issuer", matchIfMissing = true)
public class LocalOidcController {

    private final LocalOidcIssuerService issuerService;
    private final LendingRuntimeProperties properties;

    public LocalOidcController(LocalOidcIssuerService issuerService, LendingRuntimeProperties properties) {
        this.issuerService = issuerService;
        this.properties = properties;
    }

    @GetMapping(value = "/.well-known/openid-configuration", produces = MediaType.APPLICATION_JSON_VALUE)
    public OidcDiscoveryDocument openidConfiguration(HttpServletRequest request) {
        String base = resolveBaseUrl(request);
        return new OidcDiscoveryDocument(
                properties.getIssuerUri(),
                base + "/oauth2/token",
                base + "/jwks.json",
                List.of("RS256"),
                List.of("ES256", "RS256"));
    }

    @GetMapping(value = "/jwks.json", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<String> jwks() {
        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_JSON)
                .body(issuerService.jwksJson());
    }

    @PostMapping(value = "/oauth2/token", consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    public TokenResponse token(
            @RequestHeader(value = "DPoP", required = false) String dpopProof,
            @RequestBody TokenRequest body,
            HttpServletRequest request) {
        String tokenEndpointUrl = resolveBaseUrl(request) + "/oauth2/token";
        TokenIssueResult issued = issuerService.issueDpopBoundToken(
                body.username(), body.password(), dpopProof, tokenEndpointUrl, body.scope());
        return new TokenResponse(
                issued.accessToken(),
                issued.tokenType(),
                issued.expiresIn(),
                issued.scope(),
                issued.subject());
    }

    @ExceptionHandler(LocalAuthException.class)
    public ResponseEntity<ProblemDetail> handleAuthError(LocalAuthException ex) {
        ProblemDetail pd = ProblemDetail.forStatusAndDetail(HttpStatus.UNAUTHORIZED, ex.getMessage());
        pd.setTitle("UNAUTHORIZED");
        pd.setProperty("code", "UNAUTHORIZED");
        return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                .header(HttpHeaders.WWW_AUTHENTICATE, "DPoP algs=\"ES256 RS256\"")
                .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .body(pd);
    }

    private String resolveBaseUrl(HttpServletRequest request) {
        String configured = properties.getPublicBaseUrl();
        if (configured != null && !configured.isBlank()) {
            return configured.trim().replaceAll("/+$", "");
        }
        String scheme = request.getScheme();
        String host = request.getServerName();
        int port = request.getServerPort();
        boolean defaultPort = ("http".equalsIgnoreCase(scheme) && port == 80)
                || ("https".equalsIgnoreCase(scheme) && port == 443);
        return defaultPort ? "%s://%s".formatted(scheme, host) : "%s://%s:%d".formatted(scheme, host, port);
    }

    public record TokenRequest(String username, String password, String scope) {
    }

    public record TokenResponse(
            String access_token,
            String token_type,
            long expires_in,
            String scope,
            String subject
    ) {
    }

    public record OidcDiscoveryDocument(
            String issuer,
            String token_endpoint,
            String jwks_uri,
            List<String> id_token_signing_alg_values_supported,
            List<String> dpop_signing_alg_values_supported
    ) {
    }
}
