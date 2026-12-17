package com.loanmanagement.runtime.auth;

import com.loanmanagement.dashboard.domain.model.AuthenticatedCaller;
import com.loanmanagement.runtime.config.LendingRuntimeProperties;
import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.JWSVerifier;
import com.nimbusds.jose.crypto.ECDSAVerifier;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.crypto.RSASSAVerifier;
import com.nimbusds.jose.jwk.ECKey;
import com.nimbusds.jose.jwk.JWK;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jose.jwk.source.ImmutableJWKSet;
import com.nimbusds.jose.jwk.source.JWKSource;
import com.nimbusds.jose.proc.SecurityContext;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.ParseException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Date;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

@Service
@ConditionalOnProperty(name = "lend.runtime.auth-mode", havingValue = "local-issuer", matchIfMissing = true)
public class LocalOidcIssuerService {

    private static final String DEFAULT_SCOPES =
            "lend.dashboard.read lend.hitl.write lend.wallet.write lend.wallet.read lend.compliance.write lend.loan.write lend.loan.read lend.bnpl.write lend.bnpl.read lend.bnpl.collect lend.marketplace.read lend.marketplace.write";
    private static final Set<String> ALLOWED_SCOPE_SET = Set.of(DEFAULT_SCOPES.split("\\s+"));
    private static final Duration DPOP_MAX_AGE = Duration.ofMinutes(5);
    private static final Duration CLOCK_SKEW = Duration.ofSeconds(60);

    private final LendingRuntimeProperties properties;
    private final RSAKey signingKey;
    private final Clock clock;

    @Autowired
    public LocalOidcIssuerService(LendingRuntimeProperties properties) {
        this(properties, Clock.systemUTC());
    }

    public LocalOidcIssuerService(LendingRuntimeProperties properties, Clock clock) {
        this.properties = properties;
        this.clock = clock;
        try {
            this.signingKey = new RSAKeyGenerator(2048)
                    .keyID("lend-local-oidc-" + UUID.randomUUID().toString().substring(0, 8))
                    .algorithm(JWSAlgorithm.RS256)
                    .generate();
        } catch (JOSEException ex) {
            throw new IllegalStateException("Unable to initialize local OIDC signing key", ex);
        }
    }

    @Bean
    @Primary
    public JWKSource<SecurityContext> localIssuerJwkSource() {
        return new ImmutableJWKSet<>(new JWKSet(signingKey.toPublicJWK()));
    }

    public String jwksJson() {
        return new JWKSet(signingKey.toPublicJWK()).toString();
    }

    public TokenIssueResult issueDpopBoundToken(
            String username,
            String secretInput,
            String dpopProof,
            String requestUri) {
        return issueDpopBoundToken(username, secretInput, dpopProof, requestUri, null);
    }

    public TokenIssueResult issueDpopBoundToken(
            String username,
            String secretInput,
            String dpopProof,
            String requestUri,
            String requestedScope) {
        if (!verifyOperatorCredentials(username, secretInput)) {
            throw new LocalAuthException("Invalid operator credentials");
        }
        String proofJkt = verifyDpopProofForTokenEndpoint(dpopProof, requestUri);
        String resolvedScopes = resolveGrantedScopes(requestedScope);

        Instant now = clock.instant();
        long ttl = Math.max(60, properties.getTokenTtlSeconds());
        Instant exp = now.plusSeconds(ttl);
        String subject = username.trim();

        JWTClaimsSet claims = new JWTClaimsSet.Builder()
                .issuer(properties.getIssuerUri())
                .audience(properties.getAudience())
                .subject(subject)
                .issueTime(Date.from(now))
                .expirationTime(Date.from(exp))
                .jwtID(UUID.randomUUID().toString())
                .claim("scope", resolvedScopes)
                .claim("tenant_id", AuthenticatedCaller.DEFAULT_TENANT)
                .claim("cnf", Map.of("jkt", proofJkt))
                .build();

        try {
            SignedJWT jwt = new SignedJWT(
                    new JWSHeader.Builder(JWSAlgorithm.RS256)
                            .keyID(signingKey.getKeyID())
                            .type(new JOSEObjectType("at+jwt"))
                            .build(),
                    claims);
            jwt.sign(new RSASSASigner(signingKey));
            return new TokenIssueResult(jwt.serialize(), "DPoP", ttl, resolvedScopes, subject);
        } catch (JOSEException ex) {
            throw new IllegalStateException("Failed to sign local access token", ex);
        }
    }

    private static String resolveGrantedScopes(String requestedScope) {
        if (requestedScope == null || requestedScope.isBlank()) {
            return DEFAULT_SCOPES;
        }
        Set<String> downScoped = Arrays.stream(requestedScope.trim().split("\\s+"))
                .filter(s -> !s.isBlank())
                .collect(Collectors.toCollection(LinkedHashSet::new));
        if (downScoped.isEmpty() || !ALLOWED_SCOPE_SET.containsAll(downScoped)) {
            throw new LocalAuthException("Requested scope exceeds allowed operator privileges");
        }
        return String.join(" ", downScoped);
    }

    private boolean verifyOperatorCredentials(String username, String secretInput) {
        if (username == null || username.isBlank() || secretInput == null || secretInput.isBlank()) {
            return false;
        }
        String expectedUser = properties.getOperatorUsername();
        String expectedSha256 = properties.getOperatorPasswordSha256();
        if (expectedUser == null || expectedUser.isBlank() || expectedSha256 == null || expectedSha256.isBlank()) {
            return false;
        }
        String providedSha256 = sha256Hex(secretInput);
        return MessageDigest.isEqual(
                expectedUser.trim().getBytes(StandardCharsets.UTF_8),
                username.trim().getBytes(StandardCharsets.UTF_8))
                && MessageDigest.isEqual(
                        expectedSha256.trim().toLowerCase(Locale.ROOT).getBytes(StandardCharsets.UTF_8),
                        providedSha256.getBytes(StandardCharsets.UTF_8));
    }

    private String verifyDpopProofForTokenEndpoint(String dpopProof, String expectedRequestUri) {
        if (dpopProof == null || dpopProof.isBlank()) {
            throw new LocalAuthException("DPoP proof header is required at /oauth2/token");
        }
        try {
            SignedJWT jwt = SignedJWT.parse(dpopProof.trim());
            JWSHeader header = jwt.getHeader();
            if (header.getType() == null || !"dpop+jwt".equalsIgnoreCase(header.getType().getType())) {
                throw new LocalAuthException("Invalid DPoP typ header");
            }
            JWK jwk = header.getJWK();
            if (jwk == null || jwk.isPrivate()) {
                throw new LocalAuthException("DPoP proof must include a public JWK");
            }
            JWSVerifier verifier;
            if (JWSAlgorithm.ES256.equals(header.getAlgorithm()) && jwk instanceof ECKey ecKey) {
                verifier = new ECDSAVerifier(ecKey.toECPublicKey());
            } else if (JWSAlgorithm.RS256.equals(header.getAlgorithm()) && jwk instanceof RSAKey rsaKey) {
                verifier = new RSASSAVerifier(rsaKey.toRSAPublicKey());
            } else {
                throw new LocalAuthException("Unsupported DPoP algorithm or key type");
            }
            if (!jwt.verify(verifier)) {
                throw new LocalAuthException("Invalid DPoP signature");
            }
            JWTClaimsSet claims = jwt.getJWTClaimsSet();
            String htm = claims.getStringClaim("htm");
            String htu = claims.getStringClaim("htu");
            String jti = claims.getJWTID();
            Date iat = claims.getIssueTime();
            if (jti == null || jti.isBlank() || !"POST".equalsIgnoreCase(htm) || iat == null) {
                throw new LocalAuthException("Invalid DPoP proof claims");
            }
            Instant now = clock.instant();
            if (iat.toInstant().isBefore(now.minus(DPOP_MAX_AGE)) || iat.toInstant().isAfter(now.plus(CLOCK_SKEW))) {
                throw new LocalAuthException("DPoP proof timestamp outside window");
            }
            String normClaim = normalizeUri(htu);
            String normReq = normalizeUri(expectedRequestUri);
            if (normClaim == null || !normClaim.equals(normReq)) {
                throw new LocalAuthException("DPoP htu mismatch");
            }
            return jwk.computeThumbprint().toString();
        } catch (ParseException | JOSEException ex) {
            throw new LocalAuthException("Invalid DPoP proof");
        }
    }

    private static String normalizeUri(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            URI u = URI.create(raw.trim());
            if (u.getScheme() == null || u.getHost() == null) {
                return null;
            }
            String scheme = u.getScheme().toLowerCase(Locale.ROOT);
            String host = u.getHost().toLowerCase(Locale.ROOT);
            int port = u.getPort();
            if (("http".equals(scheme) && port == 80) || ("https".equals(scheme) && port == 443)) {
                port = -1;
            }
            String path = (u.getRawPath() == null || u.getRawPath().isEmpty()) ? "/" : u.getRawPath();
            return new URI(scheme, null, host, port, path, null, null).toString();
        } catch (Exception ex) {
            return null;
        }
    }

    private static String sha256Hex(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    public record TokenIssueResult(
            String accessToken,
            String tokenType,
            long expiresIn,
            String scope,
            String subject
    ) {
    }

    public static class LocalAuthException extends RuntimeException {
        public LocalAuthException(String message) {
            super(message);
        }
    }
}
