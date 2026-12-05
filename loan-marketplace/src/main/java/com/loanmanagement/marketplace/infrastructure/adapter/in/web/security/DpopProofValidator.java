package com.loanmanagement.marketplace.infrastructure.adapter.in.web.security;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.JWSVerifier;
import com.nimbusds.jose.crypto.ECDSAVerifier;
import com.nimbusds.jose.crypto.RSASSAVerifier;
import com.nimbusds.jose.jwk.ECKey;
import com.nimbusds.jose.jwk.JWK;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.util.Base64URL;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import org.springframework.security.authentication.InsufficientAuthenticationException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.oauth2.jwt.Jwt;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.ParseException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

public class DpopProofValidator {

    private static final String DPOP_MEDIA_TYPE = "dpop+jwt";
    private static final Set<String> ALLOWED_ALGORITHMS = Set.of(
            "ES256", "ES384", "ES512", "RS256", "RS384", "RS512", "PS256", "PS384", "PS512");

    private final Clock clock;
    private final Duration maxClockSkew;
    private final ConcurrentHashMap<String, Instant> seenJtis = new ConcurrentHashMap<>();

    public DpopProofValidator() {
        this(Clock.systemUTC(), Duration.ofSeconds(60));
    }

    public DpopProofValidator(Clock clock, Duration maxClockSkew) {
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.maxClockSkew = Objects.requireNonNull(maxClockSkew, "maxClockSkew must not be null");
    }

    public void validate(String dpopHeader, String httpMethod, String normalizedRequestUri, Jwt accessToken)
            throws AuthenticationException {
        if (dpopHeader == null || dpopHeader.isBlank()) {
            throw new InsufficientAuthenticationException("Missing DPoP proof header");
        }
        Objects.requireNonNull(accessToken, "accessToken must not be null");

        SignedJWT proofJwt = parseSignedJwt(dpopHeader);
        JWSHeader header = proofJwt.getHeader();
        if (header.getType() == null || !DPOP_MEDIA_TYPE.equalsIgnoreCase(header.getType().getType())) {
            throw new InsufficientAuthenticationException("DPoP proof typ must be dpop+jwt");
        }
        if (header.getAlgorithm() == null || !ALLOWED_ALGORITHMS.contains(header.getAlgorithm().getName())) {
            throw new InsufficientAuthenticationException("Unsupported DPoP signing algorithm");
        }
        JWK jwk = header.getJWK();
        if (jwk == null || jwk.isPrivate()) {
            throw new InsufficientAuthenticationException("DPoP proof must embed a public-only JWK");
        }

        verifySignature(proofJwt, jwk);

        JWTClaimsSet claims = extractClaims(proofJwt);
        validateClaims(claims, httpMethod, normalizedRequestUri, accessToken, jwk);
    }

    private static SignedJWT parseSignedJwt(String token) {
        try {
            return SignedJWT.parse(token.trim());
        } catch (ParseException ex) {
            throw new InsufficientAuthenticationException("Malformed DPoP proof JWT", ex);
        }
    }

    private static void verifySignature(SignedJWT proofJwt, JWK jwk) {
        try {
            JWSVerifier verifier;
            if (jwk instanceof ECKey ecKey) {
                verifier = new ECDSAVerifier(ecKey);
            } else if (jwk instanceof RSAKey rsaKey) {
                verifier = new RSASSAVerifier(rsaKey);
            } else {
                throw new InsufficientAuthenticationException("Unsupported DPoP JWK key type");
            }
            if (!proofJwt.verify(verifier)) {
                throw new InsufficientAuthenticationException("Invalid DPoP proof signature");
            }
        } catch (JOSEException ex) {
            throw new InsufficientAuthenticationException("Failed to verify DPoP proof signature", ex);
        }
    }

    private static JWTClaimsSet extractClaims(SignedJWT proofJwt) {
        try {
            return proofJwt.getJWTClaimsSet();
        } catch (ParseException ex) {
            throw new InsufficientAuthenticationException("Invalid DPoP proof claims", ex);
        }
    }

    private void validateClaims(
            JWTClaimsSet claims,
            String httpMethod,
            String normalizedRequestUri,
            Jwt accessToken,
            JWK jwk) {
        String jti = claims.getJWTID();
        if (jti == null || jti.isBlank()) {
            throw new InsufficientAuthenticationException("DPoP proof requires non-blank jti");
        }
        String htm = getStringClaim(claims, "htm");
        if (htm == null || !htm.equalsIgnoreCase(httpMethod)) {
            throw new InsufficientAuthenticationException("DPoP proof htm mismatch");
        }
        String htu = getStringClaim(claims, "htu");
        if (htu == null || !htu.equals(normalizedRequestUri)) {
            throw new InsufficientAuthenticationException("DPoP proof htu mismatch");
        }

        Date issuedAt = claims.getIssueTime();
        if (issuedAt == null) {
            throw new InsufficientAuthenticationException("DPoP proof requires iat claim");
        }
        Instant now = Instant.now(clock);
        Instant iat = issuedAt.toInstant();
        if (iat.isBefore(now.minus(maxClockSkew)) || iat.isAfter(now.plus(maxClockSkew))) {
            throw new InsufficientAuthenticationException("DPoP proof iat outside allowed window");
        }

        String ath = getStringClaim(claims, "ath");
        String expectedAth = sha256Base64Url(accessToken.getTokenValue());
        if (ath == null || !constantTimeEquals(ath, expectedAth)) {
            throw new InsufficientAuthenticationException("DPoP proof ath mismatch");
        }

        String thumbprint = computeThumbprint(jwk);
        Map<String, Object> cnf = accessToken.getClaimAsMap("cnf");
        if (cnf != null && cnf.get("jkt") instanceof String boundJkt && !boundJkt.isBlank()) {
            if (!constantTimeEquals(boundJkt, thumbprint)) {
                throw new InsufficientAuthenticationException("Access token cnf.jkt does not match DPoP JWK");
            }
        }

        Instant cutoff = now.minus(maxClockSkew);
        if (seenJtis.size() > 10_000) {
            seenJtis.entrySet().removeIf(entry -> entry.getValue().isBefore(cutoff));
        }
        String replayKey = thumbprint + ":" + jti;
        Instant previous = seenJtis.putIfAbsent(replayKey, iat);
        if (previous != null && !previous.isBefore(cutoff)) {
            throw new InsufficientAuthenticationException("Replayed DPoP proof jti");
        }
        if (previous != null) {
            seenJtis.put(replayKey, iat);
        }
    }

    private static String getStringClaim(JWTClaimsSet claims, String name) {
        try {
            return claims.getStringClaim(name);
        } catch (ParseException ex) {
            throw new InsufficientAuthenticationException("Invalid DPoP claim " + name, ex);
        }
    }

    private static String computeThumbprint(JWK jwk) {
        try {
            return jwk.computeThumbprint().toString();
        } catch (JOSEException ex) {
            throw new InsufficientAuthenticationException("Failed to compute DPoP JWK thumbprint", ex);
        }
    }

    private static String sha256Base64Url(String rawAscii) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(rawAscii.getBytes(StandardCharsets.US_ASCII));
            return Base64URL.encode(digest).toString();
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private static boolean constantTimeEquals(String a, String b) {
        return MessageDigest.isEqual(
                a.getBytes(StandardCharsets.UTF_8),
                b.getBytes(StandardCharsets.UTF_8));
    }
}
