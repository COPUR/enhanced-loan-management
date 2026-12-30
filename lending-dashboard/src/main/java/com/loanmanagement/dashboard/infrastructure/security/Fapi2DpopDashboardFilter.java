package com.loanmanagement.dashboard.infrastructure.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.loanmanagement.dashboard.domain.model.AuthenticatedCaller;
import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.JWSVerifier;
import com.nimbusds.jose.crypto.ECDSAVerifier;
import com.nimbusds.jose.crypto.RSASSAVerifier;
import com.nimbusds.jose.jwk.ECKey;
import com.nimbusds.jose.jwk.JWK;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.source.JWKSource;
import com.nimbusds.jose.proc.BadJOSEException;
import com.nimbusds.jose.proc.DefaultJOSEObjectTypeVerifier;
import com.nimbusds.jose.proc.JWSVerificationKeySelector;
import com.nimbusds.jose.proc.SecurityContext;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.nimbusds.jwt.proc.DefaultJWTClaimsVerifier;
import com.nimbusds.jwt.proc.DefaultJWTProcessor;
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
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.ParseException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.Date;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class Fapi2DpopDashboardFilter extends OncePerRequestFilter {

    // RFC 9449 / FAPI 2.0: require DPoP scheme exclusively when DPoP proof enforcement is active (no silent Bearer downgrade)
    private static final Pattern AUTH_HEADER_PATTERN = Pattern.compile("^DPoP\\s+(\\S+)$");
    private static final Pattern JWS_PATTERN = Pattern.compile("^[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+$");
    private static final Pattern TRACEPARENT_PATTERN =
            Pattern.compile("^00-(?!0{32})[0-9a-f]{32}-(?!0{16})[0-9a-f]{16}-[0-9a-f]{2}$");

    private static final Set<JWSAlgorithm> ALLOWED_ACCESS_TOKEN_ALGS = Set.of(
            JWSAlgorithm.ES256,
            JWSAlgorithm.RS256,
            JWSAlgorithm.PS256);
    private static final Set<JWSAlgorithm> ALLOWED_DPOP_ALGS = Set.of(
            JWSAlgorithm.ES256,
            JWSAlgorithm.RS256);
    private static final Set<String> REQUIRED_ACCESS_CLAIMS = Set.of(
            "sub", "iss", "aud", "exp", "iat", "cnf", "scope");

    private static final Duration DPOP_MAX_AGE = Duration.ofMinutes(5);
    private static final Duration CLOCK_SKEW = Duration.ofSeconds(60);
    public static final int DEFAULT_MAX_SEEN_JTIS = 10_000;

    private final ObjectMapper objectMapper;
    private final Clock clock;
    private final DefaultJWTProcessor<SecurityContext> jwtProcessor;
    private final int maxSeenJtis;
    private final Map<String, Instant> seenDpopJtis = new LinkedHashMap<>();

    public Fapi2DpopDashboardFilter(
            ObjectMapper objectMapper,
            JWKSource<SecurityContext> jwkSource,
            String expectedIssuer,
            String expectedAudience,
            Clock clock) {
        this(objectMapper, jwkSource, expectedIssuer, expectedAudience, clock, DEFAULT_MAX_SEEN_JTIS);
    }

    public Fapi2DpopDashboardFilter(
            ObjectMapper objectMapper,
            JWKSource<SecurityContext> jwkSource,
            String expectedIssuer,
            String expectedAudience,
            Clock clock,
            int maxSeenJtis) {
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        if (maxSeenJtis < 1) {
            throw new IllegalArgumentException("maxSeenJtis must be >= 1");
        }
        this.maxSeenJtis = maxSeenJtis;
        this.jwtProcessor = jwkSource == null
                ? null
                : buildJwtProcessor(
                        jwkSource,
                        Objects.requireNonNull(expectedIssuer, "expectedIssuer must not be null"),
                        Objects.requireNonNull(expectedAudience, "expectedAudience must not be null"),
                        this.clock);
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
            writeProblem(response, HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", "Invalid Authorization scheme; expected DPoP");
            return;
        }

        String dpopHeader = request.getHeader("DPoP");
        if (dpopHeader == null || !JWS_PATTERN.matcher(dpopHeader.trim()).matches()) {
            writeProblem(response, HttpStatus.UNAUTHORIZED, "INVALID_DPOP_PROOF", "Missing or invalid DPoP proof JWS header");
            return;
        }

        String accessToken = authMatcher.group(1);
        VerifiedToken verifiedToken = verifyAccessToken(accessToken);
        if (verifiedToken == null) {
            writeProblem(response, HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", "Invalid or unverifiable FAPI2 access token");
            return;
        }

        String resolvedTenantId = verifiedToken.tenantId();
        if (resolvedTenantId == null || resolvedTenantId.isBlank()) {
            String headerTenant = request.getHeader("X-Tenant-Id");
            if (headerTenant == null || headerTenant.isBlank() || !isValidUuid(headerTenant.trim())) {
                writeProblem(response, HttpStatus.FORBIDDEN, "TENANT_FORBIDDEN",
                        "Missing signed tenant_id claim and no verified X-Tenant-Id membership");
                return;
            }
            writeProblem(response, HttpStatus.FORBIDDEN, "TENANT_FORBIDDEN",
                    "Caller membership in requested tenant is not verified");
            return;
        }

        String interactionId = request.getHeader("X-FAPI-Interaction-ID");
        String traceparent = request.getHeader("traceparent");
        if (!isValidUuid(interactionId) || traceparent == null || !TRACEPARENT_PATTERN.matcher(traceparent.trim()).matches()) {
            writeProblem(response, HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "X-FAPI-Interaction-ID (UUID) and non-zero W3C traceparent headers are required");
            return;
        }

        if (!verifyDpopProof(dpopHeader.trim(), accessToken, verifiedToken.cnfJkt(), request)) {
            writeProblem(response, HttpStatus.UNAUTHORIZED, "INVALID_DPOP_PROOF", "Invalid or unbound DPoP proof");
            return;
        }

        AuthenticatedCaller caller = new AuthenticatedCaller(verifiedToken.subject(), resolvedTenantId);
        UsernamePasswordAuthenticationToken authentication =
                new UsernamePasswordAuthenticationToken(caller, null, verifiedToken.authorities());
        try {
            SecurityContextHolder.getContext().setAuthentication(authentication);
            filterChain.doFilter(request, response);
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    private VerifiedToken verifyAccessToken(String token) {
        if (jwtProcessor == null || !JWS_PATTERN.matcher(token).matches()) {
            return null;
        }
        try {
            SignedJWT signedJwt = SignedJWT.parse(token);
            if (!ALLOWED_ACCESS_TOKEN_ALGS.contains(signedJwt.getHeader().getAlgorithm())) {
                return null;
            }
            JWTClaimsSet claims = jwtProcessor.process(signedJwt, null);
            String subject = claims.getSubject();
            String scope = claims.getStringClaim("scope");
            String rawTenant = claims.getStringClaim("tenant_id");
            String tenantId = (rawTenant == null || rawTenant.isBlank()) ? null : rawTenant.trim();
            Map<String, Object> cnf = claims.getJSONObjectClaim("cnf");
            Object rawJkt = cnf == null ? null : cnf.get("jkt");
            String cnfJkt = rawJkt instanceof String s ? s.trim() : null;
            if (subject == null || subject.isBlank()
                    || scope == null || scope.isBlank()
                    || cnfJkt == null || cnfJkt.isBlank()) {
                return null;
            }
            List<SimpleGrantedAuthority> authorities = Arrays.stream(scope.trim().split("\\s+"))
                    .filter(s -> !s.isBlank())
                    .map(s -> new SimpleGrantedAuthority("SCOPE_" + s))
                    .toList();
            if (authorities.isEmpty()) {
                return null;
            }
            return new VerifiedToken(subject.trim(), tenantId, cnfJkt, authorities);
        } catch (ParseException | BadJOSEException | JOSEException ex) {
            return null;
        }
    }

    private boolean verifyDpopProof(
            String dpopToken,
            String accessToken,
            String expectedJkt,
            HttpServletRequest request) {
        try {
            SignedJWT dpopJwt = SignedJWT.parse(dpopToken);
            JWSHeader header = dpopJwt.getHeader();
            JOSEObjectType typ = header.getType();
            if (typ == null || !"dpop+jwt".equalsIgnoreCase(typ.getType())) {
                return false;
            }
            JWSAlgorithm alg = header.getAlgorithm();
            if (alg == null || !ALLOWED_DPOP_ALGS.contains(alg)) {
                return false;
            }
            JWK embeddedJwk = header.getJWK();
            if (embeddedJwk == null || embeddedJwk.isPrivate()) {
                return false;
            }
            JWSVerifier verifier = verifierFor(alg, embeddedJwk);
            if (verifier == null || !dpopJwt.verify(verifier)) {
                return false;
            }

            // 1. Verify cnf.jkt binding BEFORE claiming jti
            String proofJkt = embeddedJwk.computeThumbprint().toString();
            if (!constantTimeEquals(proofJkt, expectedJkt)) {
                return false;
            }

            JWTClaimsSet claims = dpopJwt.getJWTClaimsSet();
            String jti = claims.getJWTID();
            String htm = claims.getStringClaim("htm");
            String htu = claims.getStringClaim("htu");
            String ath = claims.getStringClaim("ath");
            Date iatDate = claims.getIssueTime();
            if (jti == null || jti.isBlank()
                    || htm == null || !htm.equalsIgnoreCase(request.getMethod())
                    || htu == null || htu.isBlank()
                    || ath == null || ath.isBlank()
                    || iatDate == null) {
                return false;
            }

            // 2. Verify iat freshness BEFORE claiming jti
            Instant now = clock.instant();
            Instant iat = iatDate.toInstant();
            if (iat.isBefore(now.minus(DPOP_MAX_AGE)) || iat.isAfter(now.plus(CLOCK_SKEW))) {
                return false;
            }

            // 3. Verify strict RFC 9449 §4.3 htu match (rejecting query, fragment, userinfo) BEFORE claiming jti
            String normalizedClaimHtu = normalizeHtu(htu);
            String normalizedRequestHtu = normalizeRequestHtu(request);
            if (normalizedClaimHtu == null || !normalizedClaimHtu.equals(normalizedRequestHtu)) {
                return false;
            }

            // 4. Verify ath binding BEFORE claiming jti
            String expectedAth = sha256Base64Url(accessToken);
            if (!constantTimeEquals(ath, expectedAth)) {
                return false;
            }

            // 5. Claim jti strictly AFTER all cryptographic, binding, and freshness checks succeed
            return claimJtiOnce(proofJkt + ":" + jti, now);
        } catch (ParseException | JOSEException ex) {
            return false;
        }
    }

    public synchronized boolean claimJtiOnce(String cacheKey, Instant now) {
        seenDpopJtis.entrySet().removeIf(entry -> !entry.getValue().isAfter(now));
        Instant existingExpiry = seenDpopJtis.get(cacheKey);
        if (existingExpiry != null && existingExpiry.isAfter(now)) {
            return false;
        }
        while (seenDpopJtis.size() >= maxSeenJtis) {
            Iterator<String> oldest = seenDpopJtis.keySet().iterator();
            if (oldest.hasNext()) {
                oldest.next();
                oldest.remove();
            } else {
                break;
            }
        }
        Instant expiresAt = now.plus(DPOP_MAX_AGE).plus(CLOCK_SKEW);
        seenDpopJtis.put(cacheKey, expiresAt);
        return true;
    }

    public synchronized int seenJtiCount() {
        return seenDpopJtis.size();
    }

    private static DefaultJWTProcessor<SecurityContext> buildJwtProcessor(
            JWKSource<SecurityContext> jwkSource,
            String expectedIssuer,
            String expectedAudience,
            Clock clock) {
        DefaultJWTProcessor<SecurityContext> processor = new DefaultJWTProcessor<>();
        Set<JOSEObjectType> allowedTypes = new HashSet<>(Arrays.asList(
                JOSEObjectType.JWT,
                new JOSEObjectType("at+jwt"),
                null));
        processor.setJWSTypeVerifier(new DefaultJOSEObjectTypeVerifier<>(allowedTypes));
        processor.setJWSKeySelector(new JWSVerificationKeySelector<>(ALLOWED_ACCESS_TOKEN_ALGS, jwkSource));

        DefaultJWTClaimsVerifier<SecurityContext> claimsVerifier = new DefaultJWTClaimsVerifier<>(
                Collections.singleton(expectedAudience),
                new JWTClaimsSet.Builder().issuer(expectedIssuer).build(),
                new HashSet<>(REQUIRED_ACCESS_CLAIMS),
                Collections.emptySet()) {
            @Override
            protected Date currentTime() {
                return Date.from(clock.instant());
            }
        };
        claimsVerifier.setMaxClockSkew((int) CLOCK_SKEW.toSeconds());
        processor.setJWTClaimsSetVerifier(claimsVerifier);
        return processor;
    }

    private static JWSVerifier verifierFor(JWSAlgorithm alg, JWK jwk) throws JOSEException {
        if (JWSAlgorithm.ES256.equals(alg) && jwk instanceof ECKey ecKey) {
            return new ECDSAVerifier(ecKey.toECPublicKey());
        }
        if (JWSAlgorithm.RS256.equals(alg) && jwk instanceof RSAKey rsaKey) {
            return new RSASSAVerifier(rsaKey.toRSAPublicKey());
        }
        return null;
    }

    private static String normalizeRequestHtu(HttpServletRequest request) {
        String scheme = request.getScheme();
        String host = request.getServerName();
        int port = request.getServerPort();
        String path = request.getRequestURI();
        if (scheme == null || host == null || path == null) {
            return null;
        }
        try {
            return canonicalHttpUri(scheme, host, port, path);
        } catch (URISyntaxException ex) {
            return null;
        }
    }

    /**
     * Strict RFC 9449 §4.3 htu normalization: fails closed if query, fragment, or userinfo are present.
     */
    static String normalizeHtu(String rawHtu) {
        if (rawHtu == null || rawHtu.isBlank()) {
            return null;
        }
        try {
            URI parsed = URI.create(rawHtu.trim());
            if (parsed.getScheme() == null || parsed.getHost() == null) {
                return null;
            }
            if (parsed.getRawQuery() != null
                    || parsed.getRawFragment() != null
                    || parsed.getRawUserInfo() != null) {
                return null;
            }
            return canonicalHttpUri(
                    parsed.getScheme(),
                    parsed.getHost(),
                    parsed.getPort(),
                    parsed.getRawPath());
        } catch (IllegalArgumentException | URISyntaxException ex) {
            return null;
        }
    }

    private static String canonicalHttpUri(String rawScheme, String rawHost, int rawPort, String rawPath)
            throws URISyntaxException {
        String scheme = rawScheme.toLowerCase(Locale.ROOT);
        if (!"http".equals(scheme) && !"https".equals(scheme)) {
            return null;
        }
        String host = rawHost.toLowerCase(Locale.ROOT);
        int port = rawPort;
        if (("http".equals(scheme) && port == 80) || ("https".equals(scheme) && port == 443)) {
            port = -1;
        }
        String path = (rawPath == null || rawPath.isEmpty()) ? "/" : rawPath;
        return new URI(scheme, null, host, port, path, null, null).toString();
    }

    private static String sha256Base64Url(String asciiValue) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(asciiValue.getBytes(StandardCharsets.US_ASCII));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(digest);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private static boolean constantTimeEquals(String a, String b) {
        return a != null && b != null && MessageDigest.isEqual(
                a.getBytes(StandardCharsets.UTF_8),
                b.getBytes(StandardCharsets.UTF_8));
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
        response.setHeader("Content-Security-Policy", LendingDashboardSecurityConfig.STRICT_CSP);
        response.setHeader("X-Frame-Options", "DENY");
        response.setHeader("X-Content-Type-Options", "nosniff");
        response.setHeader("Referrer-Policy", "no-referrer");
        response.setHeader("Cache-Control", "no-store");
        objectMapper.writeValue(response.getOutputStream(), problem);
    }

    private record VerifiedToken(
            String subject,
            String tenantId,
            String cnfJkt,
            List<SimpleGrantedAuthority> authorities
    ) {
    }
}
