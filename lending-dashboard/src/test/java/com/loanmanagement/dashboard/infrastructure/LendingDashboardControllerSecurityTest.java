package com.loanmanagement.dashboard.infrastructure;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.loanmanagement.dashboard.application.service.LendingDashboardService;
import com.loanmanagement.dashboard.infrastructure.adapter.in.web.LendingDashboardController;
import com.loanmanagement.dashboard.infrastructure.adapter.in.web.LendingDashboardProblemAdvice;
import com.loanmanagement.dashboard.infrastructure.adapter.persistence.InMemoryDashboardIdempotencyStore;
import com.loanmanagement.dashboard.infrastructure.adapter.persistence.SeededDryRunLendingDashboardRepository;
import com.loanmanagement.dashboard.infrastructure.config.LendingDashboardConfig;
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
import org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration;
import org.springframework.boot.autoconfigure.orm.jpa.HibernateJpaAutoConfiguration;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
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
            InMemoryDashboardIdempotencyStore.class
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
    void servesAllReadEndpointsWithValidFapi2DpopAndScopes() throws Exception {
        String accessToken = signAccessToken("lend.dashboard.read", clientDpopKey);
        String interactionId = UUID.randomUUID().toString();

        mockMvc.perform(get("/api/v1/lend/metrics")
                        .header("Authorization", "DPoP " + accessToken)
                        .header("DPoP", signDpop("GET", "http://localhost/api/v1/lend/metrics", accessToken, clientDpopKey))
                        .header("X-FAPI-Interaction-ID", interactionId)
                        .header("traceparent", TRACEPARENT))
                .andExpect(status().isOk())
                .andExpect(header().string("X-FAPI-Interaction-ID", interactionId))
                .andExpect(header().string("traceparent", TRACEPARENT))
                .andExpect(jsonPath("$.availabilityPct").value(99.94))
                .andExpect(jsonPath("$.dryRun").value(true));

        mockMvc.perform(get("/api/v1/lend/dashboard/summary")
                        .header("Authorization", "DPoP " + accessToken)
                        .header("DPoP", signDpop("GET", "http://localhost/api/v1/lend/dashboard/summary", accessToken, clientDpopKey))
                        .header("X-FAPI-Interaction-ID", interactionId)
                        .header("traceparent", TRACEPARENT))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.kpis.length()").value(5))
                .andExpect(jsonPath("$.kpis[0].kpiId").value("LEND-KPI-01"))
                .andExpect(jsonPath("$.humanOfferAcceptanceCompliancePct").value(100.0));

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
                .andExpect(jsonPath("$.totalCount").value(6));

        mockMvc.perform(get("/api/v1/lend/mcp/hitl-approvals")
                        .header("Authorization", "DPoP " + accessToken)
                        .header("DPoP", signDpop("GET", "http://localhost/api/v1/lend/mcp/hitl-approvals", accessToken, clientDpopKey))
                        .header("X-FAPI-Interaction-ID", interactionId)
                        .header("traceparent", TRACEPARENT))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalCount").value(3));
    }

    @Test
    void enforcesFailClosedFapi2DpopHeadersReplayAndRbacScopes() throws Exception {
        String readOnlyToken = signAccessToken("lend.dashboard.read", clientDpopKey);
        String interactionId = UUID.randomUUID().toString();

        // Missing Authorization -> 401
        mockMvc.perform(get("/api/v1/lend/metrics"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));

        // Invalid traceparent (all zeros) -> 400
        String dpopForBadTrace = signDpop("GET", "http://localhost/api/v1/lend/metrics", readOnlyToken, clientDpopKey);
        mockMvc.perform(get("/api/v1/lend/metrics")
                        .header("Authorization", "DPoP " + readOnlyToken)
                        .header("DPoP", dpopForBadTrace)
                        .header("X-FAPI-Interaction-ID", interactionId)
                        .header("traceparent", "00-00000000000000000000000000000000-00f067aa0ba902b7-01"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));

        // Replay of DPoP jti -> 401
        String replayedDpop = signDpop("GET", "http://localhost/api/v1/lend/metrics", readOnlyToken, clientDpopKey);
        mockMvc.perform(get("/api/v1/lend/metrics")
                        .header("Authorization", "DPoP " + readOnlyToken)
                        .header("DPoP", replayedDpop)
                        .header("X-FAPI-Interaction-ID", interactionId)
                        .header("traceparent", TRACEPARENT))
                .andExpect(status().isOk());

        mockMvc.perform(get("/api/v1/lend/metrics")
                        .header("Authorization", "DPoP " + readOnlyToken)
                        .header("DPoP", replayedDpop)
                        .header("X-FAPI-Interaction-ID", interactionId)
                        .header("traceparent", TRACEPARENT))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("INVALID_DPOP_PROOF"));

        // Missing lend.hitl.write scope -> 403
        String decideBody = """
                {
                  "decision": "APPROVE",
                  "confirmationPhrase": "ACCEPT OFFER",
                  "reviewerId": "borrower-cust_77",
                  "kfsAcknowledged": true,
                  "reason": "Reviewed schedule"
                }
                """;
        mockMvc.perform(post("/api/v1/lend/mcp/hitl-approvals/apr_501/decide")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(decideBody)
                        .header("Authorization", "DPoP " + readOnlyToken)
                        .header("DPoP", signDpop("POST", "http://localhost/api/v1/lend/mcp/hitl-approvals/apr_501/decide", readOnlyToken, clientDpopKey))
                        .header("X-FAPI-Interaction-ID", interactionId)
                        .header("traceparent", TRACEPARENT)
                        .header("Idempotency-Key", "idem-elms40-web-403-001"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN"));
    }

    @Test
    void executesHumanOfferDecisionAndMapsProblemResponsesAccurately() throws Exception {
        String writeToken = signAccessToken("lend.dashboard.read lend.hitl.write", clientDpopKey);
        String interactionId = UUID.randomUUID().toString();
        String url = "http://localhost/api/v1/lend/mcp/hitl-approvals/apr_501/decide";

        // Missing KFS acknowledgement -> 422
        String badKfsBody = """
                {
                  "decision": "APPROVE",
                  "confirmationPhrase": "ACCEPT OFFER",
                  "reviewerId": "borrower-cust_77",
                  "kfsAcknowledged": false,
                  "reason": "Skipped KFS checkbox"
                }
                """;
        mockMvc.perform(post("/api/v1/lend/mcp/hitl-approvals/apr_501/decide")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(badKfsBody)
                        .header("Authorization", "DPoP " + writeToken)
                        .header("DPoP", signDpop("POST", url, writeToken, clientDpopKey))
                        .header("X-FAPI-Interaction-ID", interactionId)
                        .header("traceparent", TRACEPARENT)
                        .header("Idempotency-Key", "idem-elms40-web-422-001"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("HUMAN_CONFIRMATION_REQUIRED"));

        // Valid human approval -> 200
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
                        .header("traceparent", TRACEPARENT)
                        .header("Idempotency-Key", "idem-elms40-web-200-001"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("APPROVED"))
                .andExpect(jsonPath("$.decidedBy").value("borrower-cust_77"));

        // Unknown approval ID -> 404
        String missingUrl = "http://localhost/api/v1/lend/mcp/hitl-approvals/apr_999/decide";
        mockMvc.perform(post("/api/v1/lend/mcp/hitl-approvals/apr_999/decide")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(approveBody)
                        .header("Authorization", "DPoP " + writeToken)
                        .header("DPoP", signDpop("POST", missingUrl, writeToken, clientDpopKey))
                        .header("X-FAPI-Interaction-ID", interactionId)
                        .header("traceparent", TRACEPARENT)
                        .header("Idempotency-Key", "idem-elms40-web-404-001"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("HITL_APPROVAL_NOT_FOUND"));

        // Already decided with new Idempotency-Key -> 409
        mockMvc.perform(post("/api/v1/lend/mcp/hitl-approvals/apr_501/decide")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(approveBody)
                        .header("Authorization", "DPoP " + writeToken)
                        .header("DPoP", signDpop("POST", url, writeToken, clientDpopKey))
                        .header("X-FAPI-Interaction-ID", interactionId)
                        .header("traceparent", TRACEPARENT)
                        .header("Idempotency-Key", "idem-elms40-web-409-001"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("OFFER_ALREADY_DECIDED"));
    }

    private static String signAccessToken(String scope, ECKey dpopKey) throws Exception {
        String jkt = dpopKey.toPublicJWK().computeThumbprint().toString();
        JWTClaimsSet claims = new JWTClaimsSet.Builder()
                .subject("user-lending-ui")
                .issuer(ISSUER)
                .audience(AUDIENCE)
                .issueTime(Date.from(FIXED_NOW))
                .expirationTime(Date.from(FIXED_NOW.plusSeconds(600)))
                .claim("scope", scope)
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
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(accessToken.getBytes(StandardCharsets.US_ASCII));
        String ath = Base64.getUrlEncoder().withoutPadding().encodeToString(digest);
        JWTClaimsSet claims = new JWTClaimsSet.Builder()
                .jwtID(UUID.randomUUID().toString())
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
}
