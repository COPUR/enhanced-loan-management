package com.loanmanagement.dashboard.infrastructure;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.loanmanagement.dashboard.domain.model.AuthenticatedCaller;
import com.loanmanagement.dashboard.infrastructure.adapter.in.web.LendingDashboardController;
import com.loanmanagement.dashboard.infrastructure.adapter.in.web.LendingDashboardProblemAdvice;
import com.loanmanagement.dashboard.infrastructure.adapter.outbox.InMemoryDashboardOutboxAdapter;
import com.loanmanagement.dashboard.infrastructure.adapter.persistence.InMemoryDashboardIdempotencyStore;
import com.loanmanagement.dashboard.infrastructure.adapter.persistence.SeededDryRunLendingDashboardRepository;
import com.loanmanagement.dashboard.infrastructure.config.LendingDashboardConfig;
import com.loanmanagement.dashboard.infrastructure.security.Fapi2DpopDashboardFilter;
import com.loanmanagement.dashboard.infrastructure.security.LendingDashboardSecurityConfig;
import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.ECDSASigner;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.Curve;
import com.nimbusds.jose.jwk.ECKey;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.ECKeyGenerator;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jose.jwk.source.ImmutableJWKSet;
import com.nimbusds.jose.jwk.source.JWKSource;
import com.nimbusds.jose.proc.SecurityContext;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration;
import org.springframework.boot.hibernate.autoconfigure.HibernateJpaAutoConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.Date;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(
        classes = LendingDashboardControllerSecurityTest.TestApp.class,
        properties = "spring.cloud.compatibility-verifier.enabled=false")
@AutoConfigureMockMvc
class LendingDashboardControllerSecurityTest {

    private static final String ISSUER = "https://auth.fintechbankx.internal";
    private static final String AUDIENCE = "https://api.fintechbankx.internal";
    private static final String TRACEPARENT = "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01";
    private static final String DECIDE_TRACEPARENT = "00-fedcba9876543210fedcba9876543210-1234567890abcdef-01";
    private static final Instant FIXED_NOW = Instant.parse("2026-12-05T08:00:00Z");

    private static RSAKey issuerSigningKey;
    private static ECKey clientDpopKey;

    @Autowired
    private MockMvc mockMvc;

    @BeforeAll
    static void generateKeys() throws Exception {
        issuerSigningKey = new RSAKeyGenerator(2048).keyID("as-key-1").generate();
        clientDpopKey = new ECKeyGenerator(Curve.P_256).keyID("dpop-client-1").generate();
    }

    @SpringBootConfiguration
    @EnableAutoConfiguration(exclude = {DataSourceAutoConfiguration.class, HibernateJpaAutoConfiguration.class})
    @Import({
            LendingDashboardConfig.class,
            LendingDashboardSecurityConfig.class,
            LendingDashboardController.class,
            LendingDashboardProblemAdvice.class,
            SeededDryRunLendingDashboardRepository.class,
            InMemoryDashboardIdempotencyStore.class,
            InMemoryDashboardOutboxAdapter.class
    })
    static class TestApp {
        @Bean
        JWKSource<SecurityContext> testJwkSource() {
            return new ImmutableJWKSet<>(new JWKSet(issuerSigningKey.toPublicJWK()));
        }

        @Bean
        Clock testClock() {
            return Clock.fixed(FIXED_NOW, ZoneOffset.UTC);
        }
    }

    @Test
    void servesAllReadEndpointsWithStrictSecurityHeadersAndFapi2Dpop() throws Exception {
        String accessToken = signAccessToken("borrower-cust_77", AuthenticatedCaller.DEFAULT_TENANT, "lend.dashboard.read", clientDpopKey);
        String interactionId = UUID.randomUUID().toString();

        mockMvc.perform(get("/api/v1/lend/metrics")
                        .header("Authorization", "DPoP " + accessToken)
                        .header("DPoP", signDpop("GET", "http://localhost/api/v1/lend/metrics", accessToken, clientDpopKey))
                        .header("X-FAPI-Interaction-ID", interactionId)
                        .header("traceparent", TRACEPARENT))
                .andExpect(status().isOk())
                .andExpect(header().string("X-FAPI-Interaction-ID", interactionId))
                .andExpect(header().string("traceparent", TRACEPARENT))
                .andExpect(header().string("Content-Security-Policy", LendingDashboardSecurityConfig.STRICT_CSP))
                .andExpect(header().string("X-Frame-Options", "DENY"))
                .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                .andExpect(header().string("Referrer-Policy", "no-referrer"))
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.availabilityPct").value(99.94))
                .andExpect(jsonPath("$.dryRun").value(true));

        mockMvc.perform(get("/api/v1/lend/dashboard/summary")
                        .header("Authorization", "DPoP " + accessToken)
                        .header("DPoP", signDpop("GET", "http://localhost/api/v1/lend/dashboard/summary", accessToken, clientDpopKey))
                        .header("X-FAPI-Interaction-ID", interactionId)
                        .header("traceparent", TRACEPARENT))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.kpis.length()").value(5))
                .andExpect(jsonPath("$.instalmentOnTimeRatePct").value(95.6));

        mockMvc.perform(get("/api/v1/wallets")
                        .header("Authorization", "DPoP " + accessToken)
                        .header("DPoP", signDpop("GET", "http://localhost/api/v1/wallets", accessToken, clientDpopKey))
                        .header("X-FAPI-Interaction-ID", interactionId)
                        .header("traceparent", TRACEPARENT))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalCount").value(3));

        mockMvc.perform(get("/api/v1/loans")
                        .header("Authorization", "DPoP " + accessToken)
                        .header("DPoP", signDpop("GET", "http://localhost/api/v1/loans", accessToken, clientDpopKey))
                        .header("X-FAPI-Interaction-ID", interactionId)
                        .header("traceparent", TRACEPARENT))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalCount").value(7));

        mockMvc.perform(get("/api/v1/lend/mcp/hitl-approvals")
                        .header("Authorization", "DPoP " + accessToken)
                        .header("DPoP", signDpop("GET", "http://localhost/api/v1/lend/mcp/hitl-approvals", accessToken, clientDpopKey))
                        .header("X-FAPI-Interaction-ID", interactionId)
                        .header("traceparent", TRACEPARENT))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalCount").value(3));
    }

    @Test
    void enforcesDpopOnlySchemeStrictHtuPostAthJtiOrderingAndBoundedCache() throws Exception {
        String readOnlyToken = signAccessToken("borrower-cust_77", AuthenticatedCaller.DEFAULT_TENANT, "lend.dashboard.read", clientDpopKey);
        String interactionId = UUID.randomUUID().toString();

        // Reject Bearer downgrade (DPoP scheme exclusively required) -> 401
        mockMvc.perform(get("/api/v1/lend/metrics")
                        .header("Authorization", "Bearer " + readOnlyToken)
                        .header("DPoP", signDpop("GET", "http://localhost/api/v1/lend/metrics", readOnlyToken, clientDpopKey))
                        .header("X-FAPI-Interaction-ID", interactionId)
                        .header("traceparent", TRACEPARENT))
                .andExpect(status().isUnauthorized())
                .andExpect(header().string("Content-Security-Policy", LendingDashboardSecurityConfig.STRICT_CSP))
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));

        // Reject htu containing query, fragment, or userinfo per RFC 9449 §4.3
        mockMvc.perform(get("/api/v1/lend/metrics")
                        .header("Authorization", "DPoP " + readOnlyToken)
                        .header("DPoP", signDpop("GET", "http://localhost/api/v1/lend/metrics?foo=bar", readOnlyToken, clientDpopKey))
                        .header("X-FAPI-Interaction-ID", interactionId)
                        .header("traceparent", TRACEPARENT))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("INVALID_DPOP_PROOF"));

        mockMvc.perform(get("/api/v1/lend/metrics")
                        .header("Authorization", "DPoP " + readOnlyToken)
                        .header("DPoP", signDpop("GET", "http://localhost/api/v1/lend/metrics#frag", readOnlyToken, clientDpopKey))
                        .header("X-FAPI-Interaction-ID", interactionId)
                        .header("traceparent", TRACEPARENT))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("INVALID_DPOP_PROOF"));

        mockMvc.perform(get("/api/v1/lend/metrics")
                        .header("Authorization", "DPoP " + readOnlyToken)
                        .header("DPoP", signDpop("GET", "http://user@localhost/api/v1/lend/metrics", readOnlyToken, clientDpopKey))
                        .header("X-FAPI-Interaction-ID", interactionId)
                        .header("traceparent", TRACEPARENT))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("INVALID_DPOP_PROOF"));

        // Verify jti is NOT poisoned when ath validation fails: same jti works once valid ath is presented
        String sharedJti = "jti-post-ath-" + UUID.randomUUID();
        String badAthProof = signDpopWithExplicitJtiAndAth("GET", "http://localhost/api/v1/lend/metrics", sharedJti, "wrong-ath-value", clientDpopKey);
        mockMvc.perform(get("/api/v1/lend/metrics")
                        .header("Authorization", "DPoP " + readOnlyToken)
                        .header("DPoP", badAthProof)
                        .header("X-FAPI-Interaction-ID", interactionId)
                        .header("traceparent", TRACEPARENT))
                .andExpect(status().isUnauthorized());

        String validProofSameJti = signDpopWithExplicitJtiAndAth("GET", "http://localhost/api/v1/lend/metrics", sharedJti, sha256B64Url(readOnlyToken), clientDpopKey);
        mockMvc.perform(get("/api/v1/lend/metrics")
                        .header("Authorization", "DPoP " + readOnlyToken)
                        .header("DPoP", validProofSameJti)
                        .header("X-FAPI-Interaction-ID", interactionId)
                        .header("traceparent", TRACEPARENT))
                .andExpect(status().isOk());

        // Subsequent replay of the now-claimed jti MUST fail with 401
        mockMvc.perform(get("/api/v1/lend/metrics")
                        .header("Authorization", "DPoP " + readOnlyToken)
                        .header("DPoP", validProofSameJti)
                        .header("X-FAPI-Interaction-ID", interactionId)
                        .header("traceparent", TRACEPARENT))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("INVALID_DPOP_PROOF"));

        // Verify bounded JTI cache evicts oldest entries cleanly at maxSeenJtis
        Fapi2DpopDashboardFilter smallFilter = new Fapi2DpopDashboardFilter(
                new tools.jackson.databind.ObjectMapper(), null, ISSUER, AUDIENCE, Clock.fixed(FIXED_NOW, ZoneOffset.UTC), 2);
        assertThat(smallFilter.claimJtiOnce("k1", FIXED_NOW)).isTrue();
        assertThat(smallFilter.claimJtiOnce("k2", FIXED_NOW)).isTrue();
        assertThat(smallFilter.claimJtiOnce("k3", FIXED_NOW)).isTrue();
        assertThat(smallFilter.seenJtiCount()).isEqualTo(2);
    }

    @Test
    void enforcesStrictDtoUnknownFieldRejectionPrincipalBindingTenantIsolationAndTraceparentPersistence() throws Exception {
        String writeToken = signAccessToken("borrower-cust_77", AuthenticatedCaller.DEFAULT_TENANT, "lend.dashboard.read lend.hitl.write", clientDpopKey);
        String otherTenantToken = signAccessToken("ext-user-01", "tenant-other-isolated", "lend.dashboard.read lend.hitl.write", clientDpopKey);
        String interactionId = UUID.randomUUID().toString();
        String url = "http://localhost/api/v1/lend/mcp/hitl-approvals/apr_501/decide";

        // Unknown JSON field must fail closed with 400 INVALID_REQUEST
        String unknownFieldBody = """
                {
                  "decision": "APPROVE",
                  "confirmationPhrase": "ACCEPT OFFER",
                  "reviewerId": "borrower-cust_77",
                  "kfsAcknowledged": true,
                  "reason": "Valid reason",
                  "unexpectedInjectedField": "evil"
                }
                """;
        mockMvc.perform(post("/api/v1/lend/mcp/hitl-approvals/apr_501/decide")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(unknownFieldBody)
                        .header("Authorization", "DPoP " + writeToken)
                        .header("DPoP", signDpop("POST", url, writeToken, clientDpopKey))
                        .header("X-FAPI-Interaction-ID", interactionId)
                        .header("traceparent", DECIDE_TRACEPARENT)
                        .header("Idempotency-Key", "idem-elms40-unknown-001"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));

        // Spoofed reviewerId != authenticated principal -> 403 REVIEWER_PRINCIPAL_MISMATCH
        String spoofedReviewerBody = """
                {
                  "decision": "APPROVE",
                  "confirmationPhrase": "ACCEPT OFFER",
                  "reviewerId": "someone-else",
                  "kfsAcknowledged": true,
                  "reason": "Spoofing attempt"
                }
                """;
        mockMvc.perform(post("/api/v1/lend/mcp/hitl-approvals/apr_501/decide")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(spoofedReviewerBody)
                        .header("Authorization", "DPoP " + writeToken)
                        .header("DPoP", signDpop("POST", url, writeToken, clientDpopKey))
                        .header("X-FAPI-Interaction-ID", interactionId)
                        .header("traceparent", DECIDE_TRACEPARENT)
                        .header("Idempotency-Key", "idem-elms40-spoof-web-01"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("REVIEWER_PRINCIPAL_MISMATCH"));

        // Cross-tenant attempt on apr_501 -> 404 HITL_APPROVAL_NOT_FOUND
        String otherTenantBody = """
                {
                  "decision": "APPROVE",
                  "confirmationPhrase": "ACCEPT OFFER",
                  "reviewerId": "ext-user-01",
                  "kfsAcknowledged": true,
                  "reason": "Cross tenant probe"
                }
                """;
        mockMvc.perform(post("/api/v1/lend/mcp/hitl-approvals/apr_501/decide")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(otherTenantBody)
                        .header("Authorization", "DPoP " + otherTenantToken)
                        .header("DPoP", signDpop("POST", url, otherTenantToken, clientDpopKey))
                        .header("X-FAPI-Interaction-ID", interactionId)
                        .header("traceparent", DECIDE_TRACEPARENT)
                        .header("Idempotency-Key", "idem-elms40-xtenant-001"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("HITL_APPROVAL_NOT_FOUND"));

        // Valid approval persists incoming request traceparent and binds verified principal
        String approveBody = """
                {
                  "decision": "APPROVE",
                  "confirmationPhrase": "ACCEPT OFFER",
                  "reviewerId": "borrower-cust_77",
                  "kfsAcknowledged": true,
                  "reason": "Borrower verified principal, APR, and 6-month schedule"
                }
                """;
        mockMvc.perform(post("/api/v1/lend/mcp/hitl-approvals/apr_501/decide")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(approveBody)
                        .header("Authorization", "DPoP " + writeToken)
                        .header("DPoP", signDpop("POST", url, writeToken, clientDpopKey))
                        .header("X-FAPI-Interaction-ID", interactionId)
                        .header("traceparent", DECIDE_TRACEPARENT)
                        .header("Idempotency-Key", "idem-elms40-web-200-001"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("APPROVED"))
                .andExpect(jsonPath("$.decidedBy").value("borrower-cust_77"))
                .andExpect(jsonPath("$.traceparent").value(DECIDE_TRACEPARENT));
    }

    private static String signAccessToken(String subject, String tenantId, String scope, ECKey dpopKey) throws Exception {
        String jkt = dpopKey.toPublicJWK().computeThumbprint().toString();
        JWTClaimsSet claims = new JWTClaimsSet.Builder()
                .subject(subject)
                .issuer(ISSUER)
                .audience(AUDIENCE)
                .issueTime(Date.from(FIXED_NOW))
                .expirationTime(Date.from(FIXED_NOW.plusSeconds(600)))
                .claim("scope", scope)
                .claim("tenant_id", tenantId)
                .claim("cnf", Map.of("jkt", jkt))
                .build();
        JWSHeader header = new JWSHeader.Builder(JWSAlgorithm.RS256)
                .keyID(issuerSigningKey.getKeyID())
                .type(new JOSEObjectType("at+jwt"))
                .build();
        SignedJWT jwt = new SignedJWT(header, claims);
        jwt.sign(new RSASSASigner(issuerSigningKey));
        return jwt.serialize();
    }

    private static String signDpop(String method, String uri, String accessToken, ECKey dpopKey) throws Exception {
        return signDpopWithExplicitJtiAndAth(method, uri, UUID.randomUUID().toString(), sha256B64Url(accessToken), dpopKey);
    }

    private static String signDpopWithExplicitJtiAndAth(
            String method, String uri, String jti, String ath, ECKey dpopKey) throws Exception {
        JWTClaimsSet claims = new JWTClaimsSet.Builder()
                .jwtID(jti)
                .issueTime(Date.from(FIXED_NOW))
                .claim("htm", method)
                .claim("htu", uri)
                .claim("ath", ath)
                .build();
        JWSHeader header = new JWSHeader.Builder(JWSAlgorithm.ES256)
                .type(new JOSEObjectType("dpop+jwt"))
                .jwk(dpopKey.toPublicJWK())
                .build();
        SignedJWT jwt = new SignedJWT(header, claims);
        jwt.sign(new ECDSASigner(dpopKey));
        return jwt.serialize();
    }

    private static String sha256B64Url(String raw) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(raw.getBytes(StandardCharsets.US_ASCII));
        return Base64.getUrlEncoder().withoutPadding().encodeToString(digest);
    }
}
