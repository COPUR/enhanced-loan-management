package com.loanmanagement.runtime.regression;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.loanmanagement.runtime.LendingRuntimeApplication;
import com.nimbusds.jose.jwk.ECKey;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureTestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Full API Integration Regression Suite restored from {@code archive/backup-code} (ELMS-42)
 * exercising live HTTP + FAPI 2.0 ES256 DPoP auth, OIDC discovery/JWKS, RBAC allow/deny rules,
 * replay defense, and Postgres+Redis-backed dashboard/wallet/BNPL endpoints.
 */
@SuppressWarnings("removal")
@AutoConfigureTestRestTemplate
@SpringBootTest(classes = LendingRuntimeApplication.class, webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class ApiIntegrationRegressionTest {

    @DynamicPropertySource
    static void registerProps(DynamicPropertyRegistry registry) throws Exception {
        LendRegressionContainers.registerProperties(registry);
    }

    @LocalServerPort
    private int port;

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private ObjectMapper objectMapper;

    @Test
    @Order(1)
    void oidcDiscoveryJwksAndUnauthenticatedGuardsReturnStrict401() throws Exception {
        String baseUrl = "http://localhost:" + port;

        ResponseEntity<String> oidc = restTemplate.getForEntity(baseUrl + "/.well-known/openid-configuration", String.class);
        assertEquals(HttpStatus.OK, oidc.getStatusCode());
        JsonNode oidcJson = objectMapper.readTree(oidc.getBody());
        assertTrue(oidcJson.get("token_endpoint").asText().endsWith("/oauth2/token"));
        assertTrue(oidcJson.get("jwks_uri").asText().endsWith("/jwks.json"));

        ResponseEntity<String> jwks = restTemplate.getForEntity(baseUrl + "/jwks.json", String.class);
        assertEquals(HttpStatus.OK, jwks.getStatusCode());
        assertTrue(objectMapper.readTree(jwks.getBody()).get("keys").isArray());

        for (String protectedPath : List.of("/api/v1/wallets", "/api/v1/loans", "/api/v1/bnpl/purchases", "/api/v1/lend/metrics")) {
            ResponseEntity<String> unauth = restTemplate.getForEntity(baseUrl + protectedPath, String.class);
            assertEquals(HttpStatus.UNAUTHORIZED, unauth.getStatusCode(), "Expected 401 on " + protectedPath);
            assertEquals("DENY", unauth.getHeaders().getFirst("X-Frame-Options"));
            assertTrue(String.valueOf(unauth.getHeaders().getFirst("Cache-Control")).contains("no-store"));
        }

        ECKey dpopKey = LendRegressionContainers.generateDpopKey();
        HttpHeaders badAuthHeaders = new HttpHeaders();
        badAuthHeaders.setContentType(MediaType.APPLICATION_JSON);
        badAuthHeaders.set("DPoP", LendRegressionContainers.signDpopProof(dpopKey, "POST", baseUrl + "/oauth2/token", null));
        ResponseEntity<String> badToken = restTemplate.postForEntity(
                baseUrl + "/oauth2/token",
                new HttpEntity<>(objectMapper.writeValueAsString(Map.of("username", "wrong", "password", "wrong")), badAuthHeaders),
                String.class);
        assertEquals(HttpStatus.UNAUTHORIZED, badToken.getStatusCode());
    }

    @Test
    @Order(2)
    void dpopReplayProtectionAndHtuMismatchAreRejected() throws Exception {
        String baseUrl = "http://localhost:" + port;
        ECKey dpopKey = LendRegressionContainers.generateDpopKey();
        String token = LendRegressionContainers.issueOperatorAccessToken(restTemplate, objectMapper, baseUrl, dpopKey);

        String targetUrl = baseUrl + "/api/v1/lend/metrics";
        String fixedJti = "reg-replay-" + UUID.randomUUID();
        HttpHeaders headers = new HttpHeaders();
        headers.set("Authorization", "DPoP " + token);
        headers.set("DPoP", LendRegressionContainers.signDpopProofWithJti(dpopKey, "GET", targetUrl, token, fixedJti));
        headers.set("X-FAPI-Interaction-ID", UUID.randomUUID().toString());
        headers.set("traceparent", LendRegressionContainers.TRACEPARENT);

        ResponseEntity<String> first = restTemplate.exchange(targetUrl, HttpMethod.GET, new HttpEntity<>(headers), String.class);
        assertEquals(HttpStatus.OK, first.getStatusCode());

        // Replaying the same DPoP jti must be rejected with 401.
        ResponseEntity<String> replay = restTemplate.exchange(targetUrl, HttpMethod.GET, new HttpEntity<>(headers), String.class);
        assertEquals(HttpStatus.UNAUTHORIZED, replay.getStatusCode());

        // Mismatched htu must be rejected with 401.
        HttpHeaders badHtuHeaders = new HttpHeaders();
        badHtuHeaders.set("Authorization", "DPoP " + token);
        badHtuHeaders.set("DPoP", LendRegressionContainers.signDpopProof(dpopKey, "GET", baseUrl + "/api/v1/wallets", token));
        badHtuHeaders.set("X-FAPI-Interaction-ID", UUID.randomUUID().toString());
        badHtuHeaders.set("traceparent", LendRegressionContainers.TRACEPARENT);
        ResponseEntity<String> badHtu = restTemplate.exchange(targetUrl, HttpMethod.GET, new HttpEntity<>(badHtuHeaders), String.class);
        assertEquals(HttpStatus.UNAUTHORIZED, badHtu.getStatusCode());
    }

    @Test
    @Order(3)
    void rbacEnforcesScopeSeparationAcrossAllowedAndDeniedRoles() throws Exception {
        String baseUrl = "http://localhost:" + port;
        ECKey dpopKey = LendRegressionContainers.generateDpopKey();

        // Scope escalation outside DEFAULT_SCOPES must fail closed with 401.
        HttpHeaders badScopeHeaders = new HttpHeaders();
        badScopeHeaders.setContentType(MediaType.APPLICATION_JSON);
        badScopeHeaders.set("DPoP", LendRegressionContainers.signDpopProof(dpopKey, "POST", baseUrl + "/oauth2/token", null));
        ResponseEntity<String> escalatedRes = restTemplate.postForEntity(
                baseUrl + "/oauth2/token",
                new HttpEntity<>(objectMapper.writeValueAsString(Map.of(
                        "username", LendRegressionContainers.OPERATOR_USER,
                        "password", LendRegressionContainers.OPERATOR_SECRET,
                        "scope", "lend.dashboard.read admin.superuser")), badScopeHeaders),
                String.class);
        assertEquals(HttpStatus.UNAUTHORIZED, escalatedRes.getStatusCode());

        // Read-only down-scoped DPoP token is allowed on dashboard reads (200) and denied write mutations (403).
        String readOnlyToken = LendRegressionContainers.issueScopedAccessToken(
                restTemplate, objectMapper, baseUrl, dpopKey, "lend.dashboard.read lend.wallet.read");

        ResponseEntity<String> readSummary = LendRegressionContainers.dpopExchange(
                restTemplate, baseUrl, "/api/v1/lend/dashboard/summary", HttpMethod.GET, dpopKey, readOnlyToken, null, null);
        assertEquals(HttpStatus.OK, readSummary.getStatusCode());

        ResponseEntity<String> deniedStatePatch = LendRegressionContainers.dpopExchange(
                restTemplate, baseUrl, "/api/v1/acceptance/wallets/WL-RBAC-DENIED/state",
                HttpMethod.PATCH, dpopKey, readOnlyToken, "{\"status\":\"CLOSED\"}", null);
        assertEquals(HttpStatus.FORBIDDEN, deniedStatePatch.getStatusCode());

        ResponseEntity<String> deniedLoanPay = LendRegressionContainers.dpopExchange(
                restTemplate, baseUrl, "/api/v1/loans/LN-RBAC-DENIED/payments",
                HttpMethod.POST, dpopKey, readOnlyToken,
                "{\"amountMinor\":1000,\"currency\":\"TRY\",\"payoff\":false}",
                "idem-rbac-deny-" + UUID.randomUUID());
        assertEquals(HttpStatus.FORBIDDEN, deniedLoanPay.getStatusCode());
    }

    @Test
    @Order(4)
    void authenticatedDpopEndToEndApisPersistAndReturnStrictSchemaContracts() throws Exception {
        String baseUrl = "http://localhost:" + port;
        ECKey dpopKey = LendRegressionContainers.generateDpopKey();
        String token = LendRegressionContainers.issueOperatorAccessToken(restTemplate, objectMapper, baseUrl, dpopKey);
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String customer = "cust-api-" + suffix;
        String walletId = "WL-API-" + suffix;

        ResponseEntity<String> kycRes = LendRegressionContainers.dpopExchange(
                restTemplate,
                baseUrl,
                "/api/v1/acceptance/customers/" + customer + "/kyc",
                HttpMethod.PUT,
                dpopKey,
                token,
                "{\"kycPassed\":true}",
                null);
        assertEquals(HttpStatus.NO_CONTENT, kycRes.getStatusCode());

        ResponseEntity<String> openWallet = LendRegressionContainers.dpopExchange(
                restTemplate,
                baseUrl,
                "/api/v1/wallets",
                HttpMethod.POST,
                dpopKey,
                token,
                objectMapper.writeValueAsString(Map.of("walletId", walletId, "customerRef", customer, "currency", "TRY")),
                "idem-apireg-open-" + suffix);
        assertEquals(HttpStatus.CREATED, openWallet.getStatusCode());
        assertNotNull(openWallet.getBody());
        assertEquals(walletId, objectMapper.readTree(openWallet.getBody()).get("walletId").asText());

        ResponseEntity<String> summaryRes = LendRegressionContainers.dpopExchange(
                restTemplate,
                baseUrl,
                "/api/v1/lend/dashboard/summary",
                HttpMethod.GET,
                dpopKey,
                token,
                null,
                null);
        assertEquals(HttpStatus.OK, summaryRes.getStatusCode());
        JsonNode summaryJson = objectMapper.readTree(summaryRes.getBody());
        assertTrue(summaryJson.get("kpis").isArray());

        ResponseEntity<String> purchasesRes = LendRegressionContainers.dpopExchange(
                restTemplate,
                baseUrl,
                "/api/v1/bnpl/purchases",
                HttpMethod.GET,
                dpopKey,
                token,
                null,
                null);
        assertEquals(HttpStatus.OK, purchasesRes.getStatusCode());
        assertTrue(objectMapper.readTree(purchasesRes.getBody()).get("items").isArray());
    }
}
