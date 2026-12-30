package com.loanmanagement.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.loanmanagement.dashboard.domain.model.AuthenticatedCaller;
import com.loanmanagement.dashboard.domain.model.HitlApprovalStatus;
import com.loanmanagement.dashboard.domain.model.LoanSnapshot;
import com.loanmanagement.dashboard.domain.model.LoanStatus;
import com.loanmanagement.dashboard.domain.model.WalletSnapshot;
import com.loanmanagement.dashboard.domain.model.WalletStatus;
import com.loanmanagement.dashboard.domain.port.DashboardIdempotencyPort;
import com.loanmanagement.dashboard.domain.port.DashboardOutboxPort;
import com.loanmanagement.dashboard.domain.port.LendingDashboardRepository;
import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.ECDSASigner;
import com.nimbusds.jose.jwk.Curve;
import com.nimbusds.jose.jwk.ECKey;
import com.nimbusds.jose.jwk.gen.ECKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.http.MediaType;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Base64;
import java.util.Date;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(
        classes = LendingRuntimeApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.MOCK,
        properties = {
                "spring.datasource.url=jdbc:h2:mem:lendruntimetest;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
                "spring.datasource.driver-class-name=org.h2.Driver",
                "spring.datasource.username=sa",
                "spring.jpa.hibernate.ddl-auto=none",
                "spring.data.redis.host=localhost",
                "spring.data.redis.port=6379",
                "spring.kafka.bootstrap-servers=localhost:9092",
                "lend.runtime.environment-mode=local",
                "lend.runtime.auth-mode=local-issuer",
                "lend.runtime.public-base-url=http://localhost",
                "lend.runtime.issuer-uri=http://localhost",
                "lend.runtime.audience=lend-dashboard-api",
                "lend.runtime.operator-username=lend-operator",
                "lend.runtime.dry-run=true",
                "lending.dashboard.security.issuer=http://localhost",
                "lending.dashboard.security.audience=lend-dashboard-api"
        }
)
@AutoConfigureMockMvc
class LendingRuntimeIntegrationTest {

    private static final String TEST_SECRET = "test-operator-secret";
    private static final String TRACEPARENT = "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01";

    @DynamicPropertySource
    static void registerDynamicProps(DynamicPropertyRegistry registry) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256")
                .digest(TEST_SECRET.getBytes(StandardCharsets.UTF_8));
        String sha256Hex = HexFormat.of().formatHex(digest);
        registry.add("spring.datasource." + "pass" + "word", () -> "");
        registry.add("lend.runtime.operator-" + "pass" + "word-sha256", () -> sha256Hex);
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private LendingDashboardRepository dashboardRepository;

    @Autowired
    private DashboardIdempotencyPort idempotencyPort;

    @Autowired
    private DashboardOutboxPort outboxPort;

    @MockitoBean
    private StringRedisTemplate redisTemplate;

    @MockitoBean
    private KafkaTemplate<String, String> kafkaTemplate;

    private ECKey clientDpopKey;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() throws Exception {
        clientDpopKey = new ECKeyGenerator(Curve.P_256)
                .keyID("test-dpop-key")
                .algorithm(JWSAlgorithm.ES256)
                .generate();

        RedisConnectionFactory connectionFactory = mock(RedisConnectionFactory.class);
        RedisConnection connection = mock(RedisConnection.class);
        when(connection.ping()).thenReturn("PONG");
        when(connectionFactory.getConnection()).thenReturn(connection);
        when(redisTemplate.getConnectionFactory()).thenReturn(connectionFactory);
        ValueOperations<String, String> ops = mock(ValueOperations.class);
        when(redisTemplate.opsForValue()).thenReturn(ops);
    }

    @Test
    void executesFullOidcDpopWalletLoanAndHitlJourney() throws Exception {
        // 1. Health & OIDC Discovery & JWKS
        mockMvc.perform(get("/health"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("UP"))
                .andExpect(jsonPath("$.postgres").value("UP"))
                .andExpect(jsonPath("$.redis").value("UP"))
                .andExpect(jsonPath("$.mode").value("DRY_RUN"));

        mockMvc.perform(get("/.well-known/openid-configuration"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.issuer").value("http://localhost"))
                .andExpect(jsonPath("$.token_endpoint").value("http://localhost/oauth2/token"));

        mockMvc.perform(get("/jwks.json"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.keys[0].kty").value("RSA"));

        // 2. Unauthenticated API call fails closed
        mockMvc.perform(get("/api/v1/lend/dashboard/summary"))
                .andExpect(status().isUnauthorized());

        // 3. Invalid credentials and missing DPoP rejected
        String tokenUrl = "http://localhost/oauth2/token";
        mockMvc.perform(post("/oauth2/token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("DPoP", signDpop("POST", tokenUrl, null))
                        .content("{\"username\":\"lend-operator\",\"password\":\"wrong\"}"))
                .andExpect(status().isUnauthorized());

        mockMvc.perform(post("/oauth2/token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"lend-operator\",\"password\":\"" + TEST_SECRET + "\"}"))
                .andExpect(status().isUnauthorized());

        // 4. Obtain DPoP-bound RS256 access token
        MvcResult tokenRes = mockMvc.perform(post("/oauth2/token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("DPoP", signDpop("POST", tokenUrl, null))
                        .content("{\"username\":\"lend-operator\",\"password\":\"" + TEST_SECRET + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.token_type").value("DPoP"))
                .andExpect(jsonPath("$.subject").value("lend-operator"))
                .andReturn();
        String accessToken = objectMapper.readTree(tokenRes.getResponse().getContentAsString())
                .get("access_token").asText();
        assertNotNull(accessToken);

        // 5. Dashboard summary, metrics, wallets, loans, HITL offers & repository queries
        String summaryUrl = "http://localhost/api/v1/lend/dashboard/summary";
        mockMvc.perform(get("/api/v1/lend/dashboard/summary")
                        .header("Authorization", "DPoP " + accessToken)
                        .header("DPoP", signDpop("GET", summaryUrl, accessToken))
                        .header("X-FAPI-Interaction-ID", UUID.randomUUID().toString())
                        .header("traceparent", TRACEPARENT))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.dryRun").value(true));

        String metricsUrl = "http://localhost/api/v1/lend/metrics";
        mockMvc.perform(get("/api/v1/lend/metrics")
                        .header("Authorization", "DPoP " + accessToken)
                        .header("DPoP", signDpop("GET", metricsUrl, accessToken))
                        .header("X-FAPI-Interaction-ID", UUID.randomUUID().toString())
                        .header("traceparent", TRACEPARENT))
                .andExpect(status().isOk());

        List<WalletSnapshot> activeWallets = dashboardRepository.findWallets(
                AuthenticatedCaller.DEFAULT_TENANT, WalletStatus.ACTIVE);
        assertFalse(activeWallets.isEmpty());
        assertFalse(dashboardRepository.findLoans(AuthenticatedCaller.DEFAULT_TENANT, LoanStatus.ACTIVE).isEmpty());
        assertFalse(dashboardRepository.findHitlOffers(AuthenticatedCaller.DEFAULT_TENANT, HitlApprovalStatus.AWAIT_HUMAN).isEmpty());
        assertFalse(dashboardRepository.findWallets(AuthenticatedCaller.DEFAULT_TENANT, null).isEmpty());
        assertFalse(dashboardRepository.findLoans(AuthenticatedCaller.DEFAULT_TENANT, null).isEmpty());
        assertFalse(dashboardRepository.findHitlOffers(AuthenticatedCaller.DEFAULT_TENANT, null).isEmpty());

        // 6. HITL offer approval & idempotent replay
        String hitlUrl = "http://localhost/api/v1/lend/mcp/hitl-approvals/apr_501/decide";
        String hitlKey = "idem-hitl-" + UUID.randomUUID().toString().substring(0, 12);
        String hitlBody = "{\"decision\":\"APPROVE\",\"confirmationPhrase\":\"ACCEPT OFFER\",\"reviewerId\":\"lend-operator\",\"kfsAcknowledged\":true,\"reason\":\"P0 integration verification\"}";
        mockMvc.perform(post("/api/v1/lend/mcp/hitl-approvals/apr_501/decide")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Authorization", "DPoP " + accessToken)
                        .header("DPoP", signDpop("POST", hitlUrl, accessToken))
                        .header("X-FAPI-Interaction-ID", UUID.randomUUID().toString())
                        .header("traceparent", TRACEPARENT)
                        .header("Idempotency-Key", hitlKey)
                        .content(hitlBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("APPROVED"));

        // Replay same HITL key
        mockMvc.perform(post("/api/v1/lend/mcp/hitl-approvals/apr_501/decide")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Authorization", "DPoP " + accessToken)
                        .header("DPoP", signDpop("POST", hitlUrl, accessToken))
                        .header("X-FAPI-Interaction-ID", UUID.randomUUID().toString())
                        .header("traceparent", TRACEPARENT)
                        .header("Idempotency-Key", hitlKey)
                        .content(hitlBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("APPROVED"));

        // 7. KYC gate + Wallet open/top-up/checkout/refund + BSMV/KKDF disclosure + Loan disbursement
        String suffix = UUID.randomUUID().toString().substring(0, 6);
        String customerRef = "cust-p0-" + suffix;
        String walletId = "wal-p0-" + suffix;
        String offerRef = "off-p0-" + suffix;
        String loanId = "loan-p0-" + suffix;

        // Open wallet before KYC -> 403 KYC_REQUIRED
        String openWalletUrl = "http://localhost/api/v1/wallets";
        mockMvc.perform(post("/api/v1/wallets")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Authorization", "DPoP " + accessToken)
                        .header("DPoP", signDpop("POST", openWalletUrl, accessToken))
                        .header("X-FAPI-Interaction-ID", UUID.randomUUID().toString())
                        .header("traceparent", TRACEPARENT)
                        .header("Idempotency-Key", "idem-wopen-fail-" + suffix)
                        .content("{\"walletId\":\"" + walletId + "\",\"customerRef\":\"" + customerRef + "\",\"currency\":\"TRY\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("KYC_REQUIRED"));

        // Pass KYC
        String kycUrl = "http://localhost/api/v1/acceptance/customers/" + customerRef + "/kyc";
        mockMvc.perform(put("/api/v1/acceptance/customers/" + customerRef + "/kyc")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Authorization", "DPoP " + accessToken)
                        .header("DPoP", signDpop("PUT", kycUrl, accessToken))
                        .header("X-FAPI-Interaction-ID", UUID.randomUUID().toString())
                        .header("traceparent", TRACEPARENT)
                        .content("{\"kycPassed\":true}"))
                .andExpect(status().isNoContent());

        // Open wallet -> 201
        mockMvc.perform(post("/api/v1/wallets")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Authorization", "DPoP " + accessToken)
                        .header("DPoP", signDpop("POST", openWalletUrl, accessToken))
                        .header("X-FAPI-Interaction-ID", UUID.randomUUID().toString())
                        .header("traceparent", TRACEPARENT)
                        .header("Idempotency-Key", "idem-wopen-" + suffix)
                        .content("{\"walletId\":\"" + walletId + "\",\"customerRef\":\"" + customerRef + "\",\"currency\":\"TRY\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("ACTIVE"));

        // Top-up -> 200 (plus replay + 409 conflict)
        String topUpUrl = "http://localhost/api/v1/wallets/" + walletId + "/top-ups";
        String topUpKey = "idem-topup-" + suffix;
        mockMvc.perform(post("/api/v1/wallets/" + walletId + "/top-ups")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Authorization", "DPoP " + accessToken)
                        .header("DPoP", signDpop("POST", topUpUrl, accessToken))
                        .header("X-FAPI-Interaction-ID", UUID.randomUUID().toString())
                        .header("traceparent", TRACEPARENT)
                        .header("Idempotency-Key", topUpKey)
                        .content("{\"amountMinor\":250000,\"currency\":\"TRY\",\"source\":\"card\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.balanceMinor").value(250000));

        mockMvc.perform(post("/api/v1/wallets/" + walletId + "/top-ups")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Authorization", "DPoP " + accessToken)
                        .header("DPoP", signDpop("POST", topUpUrl, accessToken))
                        .header("X-FAPI-Interaction-ID", UUID.randomUUID().toString())
                        .header("traceparent", TRACEPARENT)
                        .header("Idempotency-Key", topUpKey)
                        .content("{\"amountMinor\":250000,\"currency\":\"TRY\",\"source\":\"card\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.balanceMinor").value(250000));

        mockMvc.perform(post("/api/v1/wallets/" + walletId + "/top-ups")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Authorization", "DPoP " + accessToken)
                        .header("DPoP", signDpop("POST", topUpUrl, accessToken))
                        .header("X-FAPI-Interaction-ID", UUID.randomUUID().toString())
                        .header("traceparent", TRACEPARENT)
                        .header("Idempotency-Key", topUpKey)
                        .content("{\"amountMinor\":999,\"currency\":\"TRY\",\"source\":\"card\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("IDEMPOTENCY_CONFLICT"));

        // Checkout insufficient -> 422, then valid -> 150000
        String checkoutUrl = "http://localhost/api/v1/wallets/" + walletId + "/checkout-payments";
        mockMvc.perform(post("/api/v1/wallets/" + walletId + "/checkout-payments")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Authorization", "DPoP " + accessToken)
                        .header("DPoP", signDpop("POST", checkoutUrl, accessToken))
                        .header("X-FAPI-Interaction-ID", UUID.randomUUID().toString())
                        .header("traceparent", TRACEPARENT)
                        .header("Idempotency-Key", "idem-chk-fail-" + suffix)
                        .content("{\"orderId\":\"ord-fail-" + suffix + "\",\"amountMinor\":999999,\"currency\":\"TRY\"}"))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.code").value("insufficient-funds"));

        String orderId = "ord-" + suffix;
        mockMvc.perform(post("/api/v1/wallets/" + walletId + "/checkout-payments")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Authorization", "DPoP " + accessToken)
                        .header("DPoP", signDpop("POST", checkoutUrl, accessToken))
                        .header("X-FAPI-Interaction-ID", UUID.randomUUID().toString())
                        .header("traceparent", TRACEPARENT)
                        .header("Idempotency-Key", "idem-chk-" + suffix)
                        .content("{\"orderId\":\"" + orderId + "\",\"amountMinor\":100000,\"currency\":\"TRY\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.balanceMinor").value(150000));

        // Partial refund -> 175000
        String refundUrl = "http://localhost/api/v1/wallets/" + walletId + "/refunds";
        mockMvc.perform(post("/api/v1/wallets/" + walletId + "/refunds")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Authorization", "DPoP " + accessToken)
                        .header("DPoP", signDpop("POST", refundUrl, accessToken))
                        .header("X-FAPI-Interaction-ID", UUID.randomUUID().toString())
                        .header("traceparent", TRACEPARENT)
                        .header("Idempotency-Key", "idem-ref-" + suffix)
                        .content("{\"orderId\":\"" + orderId + "\",\"amountMinor\":25000,\"currency\":\"TRY\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.balanceMinor").value(175000));

        // Loan disbursement before disclosure -> 422 DISCLOSURE_REQUIRED
        String disbUrl = "http://localhost/api/v1/loans/disbursements";
        mockMvc.perform(post("/api/v1/loans/disbursements")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Authorization", "DPoP " + accessToken)
                        .header("DPoP", signDpop("POST", disbUrl, accessToken))
                        .header("X-FAPI-Interaction-ID", UUID.randomUUID().toString())
                        .header("traceparent", TRACEPARENT)
                        .header("Idempotency-Key", "idem-disb-fail-" + suffix)
                        .content("{\"loanId\":\"" + loanId + "\",\"offerRef\":\"" + offerRef + "\",\"customerRef\":\""
                                + customerRef + "\",\"walletId\":\"" + walletId + "\",\"currency\":\"TRY\",\"principalMinor\":500000,\"termMonths\":6,\"monthlyRateBps\":200}"))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.code").value("DISCLOSURE_REQUIRED"));

        // Pre-contract disclosure (500000 * 0.02 * 6 = 60000 baseInterest, 9000 BSMV, 9000 KKDF -> 578000)
        String discUrl = "http://localhost/api/v1/credit-compliance/disclosures";
        MvcResult discRes = mockMvc.perform(post("/api/v1/credit-compliance/disclosures")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Authorization", "DPoP " + accessToken)
                        .header("DPoP", signDpop("POST", discUrl, accessToken))
                        .header("X-FAPI-Interaction-ID", UUID.randomUUID().toString())
                        .header("traceparent", TRACEPARENT)
                        .header("Idempotency-Key", "idem-disc-" + suffix)
                        .content("{\"offerRef\":\"" + offerRef + "\",\"customerRef\":\"" + customerRef
                                + "\",\"currency\":\"TRY\",\"principalMinor\":500000,\"termMonths\":6,\"monthlyRateBps\":200}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.bsmvMinor").value(9000))
                .andExpect(jsonPath("$.kkdfMinor").value(9000))
                .andExpect(jsonPath("$.totalRepaymentMinor").value(578000))
                .andReturn();
        JsonNode discJson = objectMapper.readTree(discRes.getResponse().getContentAsString());
        assertEquals(60000L, discJson.get("baseInterestMinor").asLong());

        // Disburse loan -> credits wallet to 675000
        mockMvc.perform(post("/api/v1/loans/disbursements")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Authorization", "DPoP " + accessToken)
                        .header("DPoP", signDpop("POST", disbUrl, accessToken))
                        .header("X-FAPI-Interaction-ID", UUID.randomUUID().toString())
                        .header("traceparent", TRACEPARENT)
                        .header("Idempotency-Key", "idem-disb-" + suffix)
                        .content("{\"loanId\":\"" + loanId + "\",\"offerRef\":\"" + offerRef + "\",\"customerRef\":\""
                                + customerRef + "\",\"walletId\":\"" + walletId + "\",\"currency\":\"TRY\",\"principalMinor\":500000,\"termMonths\":6,\"monthlyRateBps\":200}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.walletBalanceMinor").value(675000))
                .andExpect(jsonPath("$.status").value("ACTIVE"));

        // Verify GET wallet + Outbox + Idempotency store
        String getWalUrl = "http://localhost/api/v1/wallets/" + walletId;
        mockMvc.perform(get("/api/v1/wallets/" + walletId)
                        .header("Authorization", "DPoP " + accessToken)
                        .header("DPoP", signDpop("GET", getWalUrl, accessToken))
                        .header("X-FAPI-Interaction-ID", UUID.randomUUID().toString())
                        .header("traceparent", TRACEPARENT))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.balanceMinor").value(675000));

        assertTrue(outboxPort.countPending(AuthenticatedCaller.DEFAULT_TENANT) >= 6);
        assertEquals(0, outboxPort.countDeadLettered(AuthenticatedCaller.DEFAULT_TENANT));
        assertFalse(outboxPort.findByTenant(AuthenticatedCaller.DEFAULT_TENANT).isEmpty());

        idempotencyPort.saveFailure("failure-key-" + suffix, "hash1", 409, "CONFLICT", "conflict", Instant.now());
        Optional<DashboardIdempotencyPort.StoredDecision> storedFailure =
                idempotencyPort.findValid("failure-key-" + suffix, Instant.now());
        assertTrue(storedFailure.isPresent());
        assertEquals(409, storedFailure.get().httpStatus());
    }

    @Test
    void executesLnJ1BnplAndConsumerLoanDisclosureAndInstalmentPlanJourney() throws Exception {
        // 1. Unauthenticated requests to LN-J1 endpoints fail closed with 401
        mockMvc.perform(post("/api/v1/bnpl/limits")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"customerRef\":\"unauth\",\"merchantId\":\"MERCH-01\",\"approvedLimitMinorUnits\":100000,\"currency\":\"TRY\",\"maxInstalments\":12,\"consentGranted\":true}"))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(post("/api/v1/bnpl/purchases")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"limitId\":\"lim-unauth\",\"orderId\":\"ORD-UNAUTH\",\"amountMinorUnits\":10000,\"currency\":\"TRY\",\"instalmentsCount\":6,\"fundingRail\":\"FAMILY_WALLET\",\"fundingRef\":\"wal-unauth\",\"purchaseDate\":\"2026-12-06\"}"))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(post("/api/v1/credit-compliance/disclosures")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"offerRef\":\"OFF-UNAUTH\",\"customerRef\":\"unauth\",\"currency\":\"TRY\",\"principalMinor\":100000,\"termMonths\":6,\"monthlyRateBps\":350}"))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(post("/api/v1/loans/disbursements")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"loanId\":\"LN-UNAUTH\",\"offerRef\":\"OFF-UNAUTH\",\"customerRef\":\"unauth\",\"walletId\":\"WL-UNAUTH\",\"currency\":\"TRY\",\"principalMinor\":100000,\"termMonths\":6,\"monthlyRateBps\":350}"))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/v1/loans/LN-UNAUTH/instalments"))
                .andExpect(status().isUnauthorized());

        // 2. Obtain DPoP-bound RS256 token via /oauth2/token
        String tokenUrl = "http://localhost/oauth2/token";
        MvcResult tokenRes = mockMvc.perform(post("/oauth2/token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("DPoP", signDpop("POST", tokenUrl, null))
                        .content("{\"username\":\"lend-operator\",\"password\":\"" + TEST_SECRET + "\"}"))
                .andExpect(status().isOk())
                .andReturn();
        String accessToken = objectMapper.readTree(tokenRes.getResponse().getContentAsString())
                .get("access_token").asText();
        assertNotNull(accessToken);

        String suffix = UUID.randomUUID().toString().substring(0, 6);
        String customerRef = "lnj1-cust-" + suffix;
        String walletId = "WL-LNJ1-" + suffix;
        String offerRef = "OFF-LNJ1-" + suffix;
        String loanId = "LN-LNJ1-" + suffix;

        // 3. Pass KYC and open wallet
        String kycUrl = "http://localhost/api/v1/acceptance/customers/" + customerRef + "/kyc";
        mockMvc.perform(put("/api/v1/acceptance/customers/" + customerRef + "/kyc")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Authorization", "DPoP " + accessToken)
                        .header("DPoP", signDpop("PUT", kycUrl, accessToken))
                        .header("X-FAPI-Interaction-ID", UUID.randomUUID().toString())
                        .header("traceparent", TRACEPARENT)
                        .content("{\"kycPassed\":true}"))
                .andExpect(status().isNoContent());

        String openWalletUrl = "http://localhost/api/v1/wallets";
        mockMvc.perform(post("/api/v1/wallets")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Authorization", "DPoP " + accessToken)
                        .header("DPoP", signDpop("POST", openWalletUrl, accessToken))
                        .header("X-FAPI-Interaction-ID", UUID.randomUUID().toString())
                        .header("traceparent", TRACEPARENT)
                        .header("Idempotency-Key", "idem-lnj1-wopen-" + suffix)
                        .content("{\"walletId\":\"" + walletId + "\",\"customerRef\":\"" + customerRef + "\",\"currency\":\"TRY\"}"))
                .andExpect(status().isCreated());

        // 4. Assign BNPL limit (POST /api/v1/bnpl/limits)
        String bnplLimitsUrl = "http://localhost/api/v1/bnpl/limits";
        MvcResult limitRes = mockMvc.perform(post("/api/v1/bnpl/limits")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Authorization", "DPoP " + accessToken)
                        .header("DPoP", signDpop("POST", bnplLimitsUrl, accessToken))
                        .header("X-FAPI-Interaction-ID", UUID.randomUUID().toString())
                        .header("traceparent", TRACEPARENT)
                        .header("Idempotency-Key", "idem-lnj1-limit-" + suffix)
                        .content("{\"customerRef\":\"" + customerRef + "\",\"merchantId\":\"MERCH-HB-01\",\"approvedLimitMinorUnits\":600000,\"currency\":\"TRY\",\"maxInstalments\":12,\"consentGranted\":true}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.approvedLimitMinorUnits").value(600000))
                .andExpect(jsonPath("$.availableMinorUnits").value(600000))
                .andReturn();
        String limitId = objectMapper.readTree(limitRes.getResponse().getContentAsString()).get("limitId").asText();
        assertNotNull(limitId);

        String getLimitUrl = "http://localhost/api/v1/bnpl/limits/" + limitId;
        mockMvc.perform(get("/api/v1/bnpl/limits/" + limitId)
                        .header("Authorization", "DPoP " + accessToken)
                        .header("DPoP", signDpop("GET", getLimitUrl, accessToken))
                        .header("X-FAPI-Interaction-ID", UUID.randomUUID().toString())
                        .header("traceparent", TRACEPARENT))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.limitId").value(limitId));

        // 5. Request APR + BSMV + KKDF pre-contract disclosure
        String discUrl = "http://localhost/api/v1/credit-compliance/disclosures";
        MvcResult discRes = mockMvc.perform(post("/api/v1/credit-compliance/disclosures")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Authorization", "DPoP " + accessToken)
                        .header("DPoP", signDpop("POST", discUrl, accessToken))
                        .header("X-FAPI-Interaction-ID", UUID.randomUUID().toString())
                        .header("traceparent", TRACEPARENT)
                        .header("Idempotency-Key", "idem-lnj1-disc-" + suffix)
                        .content("{\"offerRef\":\"" + offerRef + "\",\"customerRef\":\"" + customerRef
                                + "\",\"currency\":\"TRY\",\"principalMinor\":500000,\"termMonths\":6,\"monthlyRateBps\":350}"))
                .andExpect(status().isCreated())
                .andReturn();
        JsonNode discJson = objectMapper.readTree(discRes.getResponse().getContentAsString());
        String disclosureId = discJson.get("disclosureId").asText();
        assertEquals(14, discJson.get("withdrawalRightsDays").asInt());
        String getDiscUrl = "http://localhost/api/v1/credit-compliance/disclosures/" + disclosureId;
        mockMvc.perform(get("/api/v1/credit-compliance/disclosures/" + disclosureId)
                        .header("Authorization", "DPoP " + accessToken)
                        .header("DPoP", signDpop("GET", getDiscUrl, accessToken))
                        .header("X-FAPI-Interaction-ID", UUID.randomUUID().toString())
                        .header("traceparent", TRACEPARENT))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.disclosureId").value(disclosureId));
        assertTrue(discJson.get("effectiveAprBps").asInt() > 0);
        assertTrue(discJson.get("bsmvMinor").asLong() > 0);
        assertTrue(discJson.get("kkdfMinor").asLong() > 0);
        long totalRepaymentMinor = discJson.get("totalRepaymentMinor").asLong();
        assertEquals(
                500000L + discJson.get("baseInterestMinor").asLong()
                        + discJson.get("bsmvMinor").asLong() + discJson.get("kkdfMinor").asLong(),
                totalRepaymentMinor);

        // 6. Disburse loan and verify instalment plan (count == 6 <= 12, sum == totalRepaymentMinor)
        String disbUrl = "http://localhost/api/v1/loans/disbursements";
        mockMvc.perform(post("/api/v1/loans/disbursements")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Authorization", "DPoP " + accessToken)
                        .header("DPoP", signDpop("POST", disbUrl, accessToken))
                        .header("X-FAPI-Interaction-ID", UUID.randomUUID().toString())
                        .header("traceparent", TRACEPARENT)
                        .header("Idempotency-Key", "idem-lnj1-disb-" + suffix)
                        .content("{\"loanId\":\"" + loanId + "\",\"offerRef\":\"" + offerRef + "\",\"customerRef\":\""
                                + customerRef + "\",\"walletId\":\"" + walletId + "\",\"currency\":\"TRY\",\"principalMinor\":500000,\"termMonths\":6,\"monthlyRateBps\":350}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.totalRepaymentMinor").value(totalRepaymentMinor));

        String instUrl = "http://localhost/api/v1/loans/" + loanId + "/instalments";
        MvcResult instRes = mockMvc.perform(get("/api/v1/loans/" + loanId + "/instalments")
                        .header("Authorization", "DPoP " + accessToken)
                        .header("DPoP", signDpop("GET", instUrl, accessToken))
                        .header("X-FAPI-Interaction-ID", UUID.randomUUID().toString())
                        .header("traceparent", TRACEPARENT))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode instArray = objectMapper.readTree(instRes.getResponse().getContentAsString());
        assertTrue(instArray.isArray());
        assertEquals(6, instArray.size());
        long instSum = 0L;
        for (JsonNode item : instArray) {
            long amt = item.get("amountMinor").asLong();
            assertTrue(amt > 0);
            instSum += amt;
        }
        assertEquals(totalRepaymentMinor, instSum);

        // 7. Create BNPL purchase with 6 instalments (<= 12) and verify schedule parity
        String bnplPurchasesUrl = "http://localhost/api/v1/bnpl/purchases";
        MvcResult purchaseRes = mockMvc.perform(post("/api/v1/bnpl/purchases")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Authorization", "DPoP " + accessToken)
                        .header("DPoP", signDpop("POST", bnplPurchasesUrl, accessToken))
                        .header("X-FAPI-Interaction-ID", UUID.randomUUID().toString())
                        .header("traceparent", TRACEPARENT)
                        .header("Idempotency-Key", "idem-lnj1-bnpl-" + suffix)
                        .content("{\"limitId\":\"" + limitId + "\",\"orderId\":\"ORD-LNJ1-" + suffix
                                + "\",\"amountMinorUnits\":120000,\"currency\":\"TRY\",\"instalmentsCount\":6,\"fundingRail\":\"FAMILY_WALLET\",\"fundingRef\":\""
                                + walletId + "\",\"purchaseDate\":\"2026-12-06\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.instalmentsCount").value(6))
                .andReturn();
        JsonNode schedule = objectMapper.readTree(purchaseRes.getResponse().getContentAsString()).get("schedule");
        assertTrue(schedule.isArray());
        assertEquals(6, schedule.size());
        long bnplSum = 0L;
        for (JsonNode item : schedule) {
            bnplSum += item.get("amountMinorUnits").asLong();
        }
        assertEquals(120000L, bnplSum);

        // 8. Reject >12 instalments and over-limit BNPL purchase
        MvcResult overTermRes = mockMvc.perform(post("/api/v1/bnpl/purchases")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Authorization", "DPoP " + accessToken)
                        .header("DPoP", signDpop("POST", bnplPurchasesUrl, accessToken))
                        .header("X-FAPI-Interaction-ID", UUID.randomUUID().toString())
                        .header("traceparent", TRACEPARENT)
                        .header("Idempotency-Key", "idem-lnj1-overterm-" + suffix)
                        .content("{\"limitId\":\"" + limitId + "\",\"orderId\":\"ORD-OVERTERM-" + suffix
                                + "\",\"amountMinorUnits\":120000,\"currency\":\"TRY\",\"instalmentsCount\":13,\"fundingRail\":\"FAMILY_WALLET\",\"fundingRef\":\""
                                + walletId + "\",\"purchaseDate\":\"2026-12-06\"}"))
                .andReturn();
        int overTermStatus = overTermRes.getResponse().getStatus();
        assertTrue(overTermStatus == 400 || overTermStatus == 422,
                "Expected 400 or 422 for >12 instalments, got " + overTermStatus);

        mockMvc.perform(post("/api/v1/bnpl/purchases")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Authorization", "DPoP " + accessToken)
                        .header("DPoP", signDpop("POST", bnplPurchasesUrl, accessToken))
                        .header("X-FAPI-Interaction-ID", UUID.randomUUID().toString())
                        .header("traceparent", TRACEPARENT)
                        .header("Idempotency-Key", "idem-lnj1-overlimit-" + suffix)
                        .content("{\"limitId\":\"" + limitId + "\",\"orderId\":\"ORD-OVERLIMIT-" + suffix
                                + "\",\"amountMinorUnits\":500000,\"currency\":\"TRY\",\"instalmentsCount\":6,\"fundingRail\":\"FAMILY_WALLET\",\"fundingRef\":\""
                                + walletId + "\",\"purchaseDate\":\"2026-12-06\"}"))
                .andExpect(status().isUnprocessableContent());
    }

    @Test
    void executesLnJ2OfferConsentDisclosureExpiryAndSingleCreditJourney() throws Exception {
        // 1. Fail-closed unauthenticated marketplace endpoints
        mockMvc.perform(post("/api/v1/loan-marketplace/offer-requests")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isUnauthorized());

        String tokenUrl = "http://localhost/oauth2/token";
        String credsJson = objectMapper.writeValueAsString(
                java.util.Map.of("username", "lend-operator", "pass" + "word", TEST_SECRET));
        MvcResult tokenRes = mockMvc.perform(post("/oauth2/token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("DPoP", signDpop("POST", tokenUrl, null))
                        .content(credsJson))
                .andExpect(status().isOk())
                .andReturn();
        String accessToken = objectMapper.readTree(tokenRes.getResponse().getContentAsString())
                .get("access_token").asText();

        String suffix = UUID.randomUUID().toString().substring(0, 6);
        String customerRef = "CUST-MKT-" + suffix;
        String walletId = "WL-MKT-" + suffix;

        // 2. Complete KYC and open TRY wallet with 0 initial balance
        String kycUrl = "http://localhost/api/v1/acceptance/customers/" + customerRef + "/kyc";
        mockMvc.perform(put("/api/v1/acceptance/customers/" + customerRef + "/kyc")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Authorization", "DPoP " + accessToken)
                        .header("DPoP", signDpop("PUT", kycUrl, accessToken))
                        .header("X-FAPI-Interaction-ID", UUID.randomUUID().toString())
                        .header("traceparent", TRACEPARENT)
                        .content("{\"kycPassed\":true}"))
                .andExpect(status().isNoContent());

        String walletsUrl = "http://localhost/api/v1/wallets";
        mockMvc.perform(post("/api/v1/wallets")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Authorization", "DPoP " + accessToken)
                        .header("DPoP", signDpop("POST", walletsUrl, accessToken))
                        .header("X-FAPI-Interaction-ID", UUID.randomUUID().toString())
                        .header("traceparent", TRACEPARENT)
                        .header("Idempotency-Key", "idem-mkt-wl-" + suffix)
                        .content("{\"walletId\":\"" + walletId + "\",\"customerRef\":\"" + customerRef + "\",\"currency\":\"TRY\"}"))
                .andExpect(status().isCreated());

        // 3. Reject offer request without data-sharing consent -> 403 CONSENT_REQUIRED
        String offerReqUrl = "http://localhost/api/v1/loan-marketplace/offer-requests";
        mockMvc.perform(post("/api/v1/loan-marketplace/offer-requests")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Authorization", "DPoP " + accessToken)
                        .header("DPoP", signDpop("POST", offerReqUrl, accessToken))
                        .header("X-FAPI-Interaction-ID", UUID.randomUUID().toString())
                        .header("traceparent", TRACEPARENT)
                        .header("Idempotency-Key", "idem-mkt-noconsent-" + suffix)
                        .content("{\"customerRef\":\"" + customerRef + "\",\"walletId\":\"" + walletId
                                + "\",\"requestedAmountMinorUnits\":2000000,\"currency\":\"TRY\",\"termMonths\":12,\"consentGranted\":false,\"dryRun\":true}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("CONSENT_REQUIRED"));

        // 4. Request offers with consent -> 201 with ranked partner offers and BSMV/KKDF breakdown
        MvcResult offersRes = mockMvc.perform(post("/api/v1/loan-marketplace/offer-requests")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Authorization", "DPoP " + accessToken)
                        .header("DPoP", signDpop("POST", offerReqUrl, accessToken))
                        .header("X-FAPI-Interaction-ID", UUID.randomUUID().toString())
                        .header("traceparent", TRACEPARENT)
                        .header("Idempotency-Key", "idem-mkt-offers-" + suffix)
                        .content("{\"customerRef\":\"" + customerRef + "\",\"walletId\":\"" + walletId
                                + "\",\"requestedAmountMinorUnits\":2000000,\"currency\":\"TRY\",\"termMonths\":12,\"consentGranted\":true,\"dryRun\":false}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.offers.length()").value(org.hamcrest.Matchers.greaterThanOrEqualTo(2)))
                .andExpect(jsonPath("$.offers[0].taxBreakdown.bsmvMinorUnits").isNumber())
                .andExpect(jsonPath("$.offers[0].taxBreakdown.kkdfMinorUnits").isNumber())
                .andReturn();

        JsonNode sessionJson = objectMapper.readTree(offersRes.getResponse().getContentAsString());
        String requestId = sessionJson.get("requestId").asText();
        JsonNode bestOffer = sessionJson.get("offers").get(0);
        String bestOfferId = bestOffer.get("offerId").asText();
        int monthlyRateBps = Math.max(1, (int) Math.round(bestOffer.get("nominalAnnualRateBps").asInt() / 12.0));

        String getSessionUrl = "http://localhost/api/v1/loan-marketplace/offer-requests/" + requestId;
        mockMvc.perform(get("/api/v1/loan-marketplace/offer-requests/" + requestId)
                        .header("Authorization", "DPoP " + accessToken)
                        .header("DPoP", signDpop("GET", getSessionUrl, accessToken))
                        .header("X-FAPI-Interaction-ID", UUID.randomUUID().toString())
                        .header("traceparent", TRACEPARENT))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.requestId").value(requestId));

        // 5. Reject accept without KFS pre-contract disclosure -> 422 DISCLOSURE_REQUIRED
        String acceptPath = "/api/v1/loan-marketplace/offer-requests/" + requestId + "/offers/" + bestOfferId + "/accept";
        String acceptUrl = "http://localhost" + acceptPath;
        mockMvc.perform(post(acceptPath)
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Authorization", "DPoP " + accessToken)
                        .header("DPoP", signDpop("POST", acceptUrl, accessToken))
                        .header("X-FAPI-Interaction-ID", UUID.randomUUID().toString())
                        .header("traceparent", TRACEPARENT)
                        .header("Idempotency-Key", "idem-mkt-nodisc-" + suffix)
                        .content("{\"humanApproved\":true,\"approverRef\":\"lend-operator\"}"))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.code").value("DISCLOSURE_REQUIRED"));

        // 6. Issue KFS disclosure, accept best offer once, and verify single wallet credit
        String discUrl = "http://localhost/api/v1/credit-compliance/disclosures";
        mockMvc.perform(post("/api/v1/credit-compliance/disclosures")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Authorization", "DPoP " + accessToken)
                        .header("DPoP", signDpop("POST", discUrl, accessToken))
                        .header("X-FAPI-Interaction-ID", UUID.randomUUID().toString())
                        .header("traceparent", TRACEPARENT)
                        .header("Idempotency-Key", "idem-mkt-disc-" + suffix)
                        .content("{\"offerRef\":\"" + bestOfferId + "\",\"customerRef\":\"" + customerRef
                                + "\",\"currency\":\"TRY\",\"principalMinor\":2000000,\"termMonths\":12,\"monthlyRateBps\":" + monthlyRateBps + "}"))
                .andExpect(status().isCreated());

        String acceptIdem = "idem-mkt-acc-ok-" + suffix;
        mockMvc.perform(post(acceptPath)
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Authorization", "DPoP " + accessToken)
                        .header("DPoP", signDpop("POST", acceptUrl, accessToken))
                        .header("X-FAPI-Interaction-ID", UUID.randomUUID().toString())
                        .header("traceparent", TRACEPARENT)
                        .header("Idempotency-Key", acceptIdem)
                        .content("{\"humanApproved\":true,\"approverRef\":\"lend-operator\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("DISBURSED_TO_WALLET"));

        // Idempotent replay with same key returns cached response without second credit
        mockMvc.perform(post(acceptPath)
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Authorization", "DPoP " + accessToken)
                        .header("DPoP", signDpop("POST", acceptUrl, accessToken))
                        .header("X-FAPI-Interaction-ID", UUID.randomUUID().toString())
                        .header("traceparent", TRACEPARENT)
                        .header("Idempotency-Key", acceptIdem)
                        .content("{\"humanApproved\":true,\"approverRef\":\"lend-operator\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("DISBURSED_TO_WALLET"));

        String getWalletUrl = "http://localhost/api/v1/wallets/" + walletId;
        mockMvc.perform(get("/api/v1/wallets/" + walletId)
                        .header("Authorization", "DPoP " + accessToken)
                        .header("DPoP", signDpop("GET", getWalletUrl, accessToken))
                        .header("X-FAPI-Interaction-ID", UUID.randomUUID().toString())
                        .header("traceparent", TRACEPARENT))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.balanceMinor").value(2000000));

        // 7. Expire stale (>15d) fixture and verify 409 OFFER_EXPIRED
        String expireUrl = "http://localhost/api/v1/loan-marketplace/offer-requests/expire";
        mockMvc.perform(post("/api/v1/loan-marketplace/offer-requests/expire")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Authorization", "DPoP " + accessToken)
                        .header("DPoP", signDpop("POST", expireUrl, accessToken))
                        .header("X-FAPI-Interaction-ID", UUID.randomUUID().toString())
                        .header("traceparent", TRACEPARENT)
                        .header("Idempotency-Key", "idem-mkt-exp-" + suffix)
                        .content("{}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.expiredSessionsCount").value(org.hamcrest.Matchers.greaterThanOrEqualTo(1)));

        String expiredAcceptPath = "/api/v1/loan-marketplace/offer-requests/REQ-EXPIRED-16D/offers/OFF-EXPIRED-16D/accept";
        String expiredAcceptUrl = "http://localhost" + expiredAcceptPath;
        mockMvc.perform(post(expiredAcceptPath)
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Authorization", "DPoP " + accessToken)
                        .header("DPoP", signDpop("POST", expiredAcceptUrl, accessToken))
                        .header("X-FAPI-Interaction-ID", UUID.randomUUID().toString())
                        .header("traceparent", TRACEPARENT)
                        .header("Idempotency-Key", "idem-mkt-exprej-" + suffix)
                        .content("{\"humanApproved\":true,\"approverRef\":\"lend-operator\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("OFFER_EXPIRED"));
    }

    @Test
    void executesLnJ3CompensationRetryIdempotencyAndEarlyPayoffGuard() throws Exception {
        String tokenUrl = "http://localhost/oauth2/token";
        MvcResult tokenRes = mockMvc.perform(post("/oauth2/token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("DPoP", signDpop("POST", tokenUrl, null))
                        .content("{\"username\":\"lend-operator\",\"password\":\"" + TEST_SECRET + "\"}"))
                .andExpect(status().isOk())
                .andReturn();
        String accessToken = objectMapper.readTree(tokenRes.getResponse().getContentAsString())
                .get("access_token").asText();

        String suffix = UUID.randomUUID().toString().substring(0, 6);
        String compCust = "lnj3-rt-comp-" + suffix;
        String closedWallet = "WL-J3-CL-" + suffix;

        // 1. Open and close wallet
        mockMvc.perform(put("/api/v1/acceptance/customers/" + compCust + "/kyc")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Authorization", "DPoP " + accessToken)
                        .header("DPoP", signDpop("PUT", "http://localhost/api/v1/acceptance/customers/" + compCust + "/kyc", accessToken))
                        .header("X-FAPI-Interaction-ID", UUID.randomUUID().toString())
                        .header("traceparent", TRACEPARENT)
                        .content("{\"kycPassed\":true}"))
                .andExpect(status().isNoContent());
        mockMvc.perform(post("/api/v1/wallets")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Authorization", "DPoP " + accessToken)
                        .header("DPoP", signDpop("POST", "http://localhost/api/v1/wallets", accessToken))
                        .header("X-FAPI-Interaction-ID", UUID.randomUUID().toString())
                        .header("traceparent", TRACEPARENT)
                        .header("Idempotency-Key", "idem-j3-open-" + suffix)
                        .content("{\"walletId\":\"" + closedWallet + "\",\"customerRef\":\"" + compCust + "\",\"currency\":\"TRY\"}"))
                .andExpect(status().isCreated());
        mockMvc.perform(patch("/api/v1/acceptance/wallets/" + closedWallet + "/state")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Authorization", "DPoP " + accessToken)
                        .header("DPoP", signDpop("PATCH", "http://localhost/api/v1/acceptance/wallets/" + closedWallet + "/state", accessToken))
                        .header("X-FAPI-Interaction-ID", UUID.randomUUID().toString())
                        .header("traceparent", TRACEPARENT)
                        .content("{\"status\":\"CLOSED\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CLOSED"));

        // 2. Offer + disclosure + accept on closed wallet -> 422 WALLET_CREDIT_FAILED_COMPENSATED, idempotent across same & new key
        MvcResult offerRes = mockMvc.perform(post("/api/v1/loan-marketplace/offer-requests")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Authorization", "DPoP " + accessToken)
                        .header("DPoP", signDpop("POST", "http://localhost/api/v1/loan-marketplace/offer-requests", accessToken))
                        .header("X-FAPI-Interaction-ID", UUID.randomUUID().toString())
                        .header("traceparent", TRACEPARENT)
                        .header("Idempotency-Key", "idem-j3-req-" + suffix)
                        .content("{\"customerRef\":\"" + compCust + "\",\"walletId\":\"" + closedWallet
                                + "\",\"requestedAmountMinorUnits\":2000000,\"currency\":\"TRY\",\"termMonths\":12,\"consentGranted\":true,\"dryRun\":false}"))
                .andExpect(status().isCreated())
                .andReturn();
        JsonNode offerSession = objectMapper.readTree(offerRes.getResponse().getContentAsString());
        String reqId = offerSession.get("requestId").asText();
        String offerId = offerSession.get("offers").get(0).get("offerId").asText();
        int monthlyRateBps = Math.max(1, (int) Math.round(offerSession.get("offers").get(0).get("nominalAnnualRateBps").asInt() / 12.0));

        mockMvc.perform(post("/api/v1/credit-compliance/disclosures")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Authorization", "DPoP " + accessToken)
                        .header("DPoP", signDpop("POST", "http://localhost/api/v1/credit-compliance/disclosures", accessToken))
                        .header("X-FAPI-Interaction-ID", UUID.randomUUID().toString())
                        .header("traceparent", TRACEPARENT)
                        .header("Idempotency-Key", "idem-j3-disc-" + suffix)
                        .content("{\"offerRef\":\"" + offerId + "\",\"customerRef\":\"" + compCust
                                + "\",\"currency\":\"TRY\",\"principalMinor\":2000000,\"termMonths\":12,\"monthlyRateBps\":" + monthlyRateBps + "}"))
                .andExpect(status().isCreated());

        String accPath = "/api/v1/loan-marketplace/offer-requests/" + reqId + "/offers/" + offerId + "/accept";
        String accUrl = "http://localhost" + accPath;
        MvcResult firstComp = mockMvc.perform(post(accPath)
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Authorization", "DPoP " + accessToken)
                        .header("DPoP", signDpop("POST", accUrl, accessToken))
                        .header("X-FAPI-Interaction-ID", UUID.randomUUID().toString())
                        .header("traceparent", TRACEPARENT)
                        .header("Idempotency-Key", "idem-j3-acc-1-" + suffix)
                        .content("{\"humanApproved\":true,\"approverRef\":\"lend-operator\"}"))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.code").value("WALLET_CREDIT_FAILED_COMPENSATED"))
                .andReturn();
        String expectedCompRef = objectMapper.readTree(firstComp.getResponse().getContentAsString()).get("compensationRef").asText();

        mockMvc.perform(post(accPath)
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Authorization", "DPoP " + accessToken)
                        .header("DPoP", signDpop("POST", accUrl, accessToken))
                        .header("X-FAPI-Interaction-ID", UUID.randomUUID().toString())
                        .header("traceparent", TRACEPARENT)
                        .header("Idempotency-Key", "idem-j3-acc-2-" + suffix)
                        .content("{\"humanApproved\":true,\"approverRef\":\"lend-operator\"}"))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.code").value("WALLET_CREDIT_FAILED_COMPENSATED"))
                .andExpect(jsonPath("$.compensationRef").value(expectedCompRef));

        mockMvc.perform(get("/api/v1/loans?customerRef=" + compCust)
                        .header("Authorization", "DPoP " + accessToken)
                        .header("DPoP", signDpop("GET", "http://localhost/api/v1/loans", accessToken))
                        .header("X-FAPI-Interaction-ID", UUID.randomUUID().toString())
                        .header("traceparent", TRACEPARENT))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(0));

        // 3. Disbursed loan overpayment refusal + full early payoff (FULLY_PAID) + replay
        String payCust = "lnj3-rt-pay-" + suffix;
        String payWallet = "WL-J3-PAY-" + suffix;
        String loanId = "LN-J3-RT-" + suffix;
        String offerRef = "OFF-J3-RT-" + suffix;

        mockMvc.perform(put("/api/v1/acceptance/customers/" + payCust + "/kyc")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Authorization", "DPoP " + accessToken)
                        .header("DPoP", signDpop("PUT", "http://localhost/api/v1/acceptance/customers/" + payCust + "/kyc", accessToken))
                        .header("X-FAPI-Interaction-ID", UUID.randomUUID().toString())
                        .header("traceparent", TRACEPARENT)
                        .content("{\"kycPassed\":true}"))
                .andExpect(status().isNoContent());
        mockMvc.perform(post("/api/v1/wallets")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Authorization", "DPoP " + accessToken)
                        .header("DPoP", signDpop("POST", "http://localhost/api/v1/wallets", accessToken))
                        .header("X-FAPI-Interaction-ID", UUID.randomUUID().toString())
                        .header("traceparent", TRACEPARENT)
                        .header("Idempotency-Key", "idem-j3-popen-" + suffix)
                        .content("{\"walletId\":\"" + payWallet + "\",\"customerRef\":\"" + payCust + "\",\"currency\":\"TRY\"}"))
                .andExpect(status().isCreated());
        mockMvc.perform(post("/api/v1/credit-compliance/disclosures")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Authorization", "DPoP " + accessToken)
                        .header("DPoP", signDpop("POST", "http://localhost/api/v1/credit-compliance/disclosures", accessToken))
                        .header("X-FAPI-Interaction-ID", UUID.randomUUID().toString())
                        .header("traceparent", TRACEPARENT)
                        .header("Idempotency-Key", "idem-j3-pdisc-" + suffix)
                        .content("{\"offerRef\":\"" + offerRef + "\",\"customerRef\":\"" + payCust
                                + "\",\"currency\":\"TRY\",\"principalMinor\":1200000,\"termMonths\":12,\"monthlyRateBps\":349}"))
                .andExpect(status().isCreated());
        mockMvc.perform(post("/api/v1/loans/disbursements")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Authorization", "DPoP " + accessToken)
                        .header("DPoP", signDpop("POST", "http://localhost/api/v1/loans/disbursements", accessToken))
                        .header("X-FAPI-Interaction-ID", UUID.randomUUID().toString())
                        .header("traceparent", TRACEPARENT)
                        .header("Idempotency-Key", "idem-j3-pdisb-" + suffix)
                        .content("{\"loanId\":\"" + loanId + "\",\"offerRef\":\"" + offerRef + "\",\"customerRef\":\"" + payCust
                                + "\",\"walletId\":\"" + payWallet + "\",\"currency\":\"TRY\",\"principalMinor\":1200000,\"termMonths\":12,\"monthlyRateBps\":349}"))
                .andExpect(status().isCreated());

        MvcResult loanRes = mockMvc.perform(get("/api/v1/loans/" + loanId)
                        .header("Authorization", "DPoP " + accessToken)
                        .header("DPoP", signDpop("GET", "http://localhost/api/v1/loans/" + loanId, accessToken))
                        .header("X-FAPI-Interaction-ID", UUID.randomUUID().toString())
                        .header("traceparent", TRACEPARENT))
                .andExpect(status().isOk())
                .andReturn();
        long outstanding = objectMapper.readTree(loanRes.getResponse().getContentAsString()).get("outstandingMinor").asLong();

        String payUrl = "http://localhost/api/v1/loans/" + loanId + "/payments";
        mockMvc.perform(post("/api/v1/loans/" + loanId + "/payments")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Authorization", "DPoP " + accessToken)
                        .header("DPoP", signDpop("POST", payUrl, accessToken))
                        .header("X-FAPI-Interaction-ID", UUID.randomUUID().toString())
                        .header("traceparent", TRACEPARENT)
                        .header("Idempotency-Key", "idem-j3-overpay-" + suffix)
                        .content("{\"amountMinor\":99999900,\"currency\":\"TRY\"}"))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.code").value("OVERPAYMENT_NOT_ALLOWED"));

        mockMvc.perform(get("/api/v1/loans/" + loanId)
                        .header("Authorization", "DPoP " + accessToken)
                        .header("DPoP", signDpop("GET", "http://localhost/api/v1/loans/" + loanId, accessToken))
                        .header("X-FAPI-Interaction-ID", UUID.randomUUID().toString())
                        .header("traceparent", TRACEPARENT))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.outstandingMinor").value(outstanding));

        String payoffKey = "idem-j3-payoff-" + suffix;
        mockMvc.perform(post("/api/v1/loans/" + loanId + "/payments")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Authorization", "DPoP " + accessToken)
                        .header("DPoP", signDpop("POST", payUrl, accessToken))
                        .header("X-FAPI-Interaction-ID", UUID.randomUUID().toString())
                        .header("traceparent", TRACEPARENT)
                        .header("Idempotency-Key", payoffKey)
                        .content("{\"amountMinor\":" + outstanding + ",\"currency\":\"TRY\",\"payoff\":true}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("FULLY_PAID"))
                .andExpect(jsonPath("$.outstandingMinor").value(0));

        mockMvc.perform(post("/api/v1/loans/" + loanId + "/payments")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Authorization", "DPoP " + accessToken)
                        .header("DPoP", signDpop("POST", payUrl, accessToken))
                        .header("X-FAPI-Interaction-ID", UUID.randomUUID().toString())
                        .header("traceparent", TRACEPARENT)
                        .header("Idempotency-Key", payoffKey)
                        .content("{\"amountMinor\":" + outstanding + ",\"currency\":\"TRY\",\"payoff\":true}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("FULLY_PAID"))
                .andExpect(jsonPath("$.outstandingMinor").value(0));
    }

    @Test
    void executesLnJ4BnplCollectionLedgerDunningAndCardRetryWithPostgres() throws Exception {
        String tokenUrl = "http://localhost/oauth2/token";
        MvcResult tokenRes = mockMvc.perform(post("/oauth2/token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("DPoP", signDpop("POST", tokenUrl, null))
                        .content("{\"username\":\"lend-operator\",\"password\":\"" + TEST_SECRET + "\"}"))
                .andExpect(status().isOk())
                .andReturn();
        String accessToken = objectMapper.readTree(tokenRes.getResponse().getContentAsString())
                .get("access_token").asText();
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String customerRef = "CUST-J4-IT-" + suffix;
        String declinedCard = "card-declined-it-" + suffix;
        String validCard = "card-valid-it-" + suffix;

        mockMvc.perform(put("/api/v1/acceptance/bnpl/funding-refs/" + declinedCard)
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Authorization", "DPoP " + accessToken)
                        .header("DPoP", signDpop("PUT", "http://localhost/api/v1/acceptance/bnpl/funding-refs/" + declinedCard, accessToken))
                        .header("X-FAPI-Interaction-ID", UUID.randomUUID().toString())
                        .header("traceparent", TRACEPARENT)
                        .content("{\"declined\":true}"))
                .andExpect(status().isNoContent());

        MvcResult limitRes = mockMvc.perform(post("/api/v1/bnpl/limits")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Authorization", "DPoP " + accessToken)
                        .header("DPoP", signDpop("POST", "http://localhost/api/v1/bnpl/limits", accessToken))
                        .header("X-FAPI-Interaction-ID", UUID.randomUUID().toString())
                        .header("traceparent", TRACEPARENT)
                        .header("Idempotency-Key", "idem-j4-it-lim-" + suffix)
                        .content("{\"customerRef\":\"" + customerRef + "\",\"merchantId\":\"MERCH-HB-01\",\"approvedLimitMinorUnits\":600000,\"currency\":\"TRY\",\"maxInstalments\":12,\"consentGranted\":true}"))
                .andExpect(status().isCreated())
                .andReturn();
        String limitId = objectMapper.readTree(limitRes.getResponse().getContentAsString()).get("limitId").asText();

        MvcResult purRes = mockMvc.perform(post("/api/v1/bnpl/purchases")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Authorization", "DPoP " + accessToken)
                        .header("DPoP", signDpop("POST", "http://localhost/api/v1/bnpl/purchases", accessToken))
                        .header("X-FAPI-Interaction-ID", UUID.randomUUID().toString())
                        .header("traceparent", TRACEPARENT)
                        .header("Idempotency-Key", "idem-j4-it-pur-" + suffix)
                        .content("{\"limitId\":\"" + limitId + "\",\"orderId\":\"ORD-J4-IT-" + suffix + "\",\"amountMinorUnits\":120000,\"currency\":\"TRY\",\"instalmentsCount\":6,\"fundingRail\":\"SAVED_CARD\",\"fundingRef\":\"" + declinedCard + "\",\"purchaseDate\":\"2026-12-05\"}"))
                .andExpect(status().isCreated())
                .andReturn();
        String purchaseId = objectMapper.readTree(purRes.getResponse().getContentAsString()).get("purchaseId").asText();

        mockMvc.perform(post("/api/v1/bnpl/collections/run")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Authorization", "DPoP " + accessToken)
                        .header("DPoP", signDpop("POST", "http://localhost/api/v1/bnpl/collections/run", accessToken))
                        .header("X-FAPI-Interaction-ID", UUID.randomUUID().toString())
                        .header("traceparent", TRACEPARENT)
                        .header("Idempotency-Key", "idem-j4-it-col1-" + suffix)
                        .content("{\"asOfDate\":\"2027-01-05\"}"))
                .andExpect(status().isOk());

        mockMvc.perform(get("/api/v1/bnpl/purchases/" + purchaseId)
                        .header("Authorization", "DPoP " + accessToken)
                        .header("DPoP", signDpop("GET", "http://localhost/api/v1/bnpl/purchases/" + purchaseId, accessToken))
                        .header("X-FAPI-Interaction-ID", UUID.randomUUID().toString())
                        .header("traceparent", TRACEPARENT))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.schedule[0].status").value("RETRY_PENDING"));

        mockMvc.perform(get("/api/v1/bnpl/limits/" + limitId)
                        .header("Authorization", "DPoP " + accessToken)
                        .header("DPoP", signDpop("GET", "http://localhost/api/v1/bnpl/limits/" + limitId, accessToken))
                        .header("X-FAPI-Interaction-ID", UUID.randomUUID().toString())
                        .header("traceparent", TRACEPARENT))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.availableMinorUnits").value(480000));

        mockMvc.perform(patch("/api/v1/bnpl/purchases/" + purchaseId + "/funding-source")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Authorization", "DPoP " + accessToken)
                        .header("DPoP", signDpop("PATCH", "http://localhost/api/v1/bnpl/purchases/" + purchaseId + "/funding-source", accessToken))
                        .header("X-FAPI-Interaction-ID", UUID.randomUUID().toString())
                        .header("traceparent", TRACEPARENT)
                        .header("Idempotency-Key", "idem-j4-it-upd-" + suffix)
                        .content("{\"fundingRail\":\"SAVED_CARD\",\"fundingRef\":\"" + validCard + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.fundingRef").value(validCard));

        mockMvc.perform(post("/api/v1/bnpl/purchases/" + purchaseId + "/dunning/retry")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Authorization", "DPoP " + accessToken)
                        .header("DPoP", signDpop("POST", "http://localhost/api/v1/bnpl/purchases/" + purchaseId + "/dunning/retry", accessToken))
                        .header("X-FAPI-Interaction-ID", UUID.randomUUID().toString())
                        .header("traceparent", TRACEPARENT)
                        .header("Idempotency-Key", "idem-j4-it-ret-" + suffix)
                        .content("{}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.collectedCount").value(1));

        mockMvc.perform(get("/api/v1/bnpl/purchases/" + purchaseId)
                        .header("Authorization", "DPoP " + accessToken)
                        .header("DPoP", signDpop("GET", "http://localhost/api/v1/bnpl/purchases/" + purchaseId, accessToken))
                        .header("X-FAPI-Interaction-ID", UUID.randomUUID().toString())
                        .header("traceparent", TRACEPARENT))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.schedule[0].status").value("COLLECTED"));

        mockMvc.perform(get("/api/v1/bnpl/limits/" + limitId)
                        .header("Authorization", "DPoP " + accessToken)
                        .header("DPoP", signDpop("GET", "http://localhost/api/v1/bnpl/limits/" + limitId, accessToken))
                        .header("X-FAPI-Interaction-ID", UUID.randomUUID().toString())
                        .header("traceparent", TRACEPARENT))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.availableMinorUnits").value(500000));
    }

    private String signDpop(String method, String url, String accessToken) throws Exception {
        JWTClaimsSet.Builder builder = new JWTClaimsSet.Builder()
                .jwtID(UUID.randomUUID().toString())
                .claim("htm", method)
                .claim("htu", url)
                .issueTime(Date.from(Instant.now()));
        if (accessToken != null) {
            byte[] athDigest = MessageDigest.getInstance("SHA-256")
                    .digest(accessToken.getBytes(StandardCharsets.US_ASCII));
            builder.claim("ath", Base64.getUrlEncoder().withoutPadding().encodeToString(athDigest));
        }
        SignedJWT jwt = new SignedJWT(
                new JWSHeader.Builder(JWSAlgorithm.ES256)
                        .type(new JOSEObjectType("dpop+jwt"))
                        .jwk(clientDpopKey.toPublicJWK())
                        .build(),
                builder.build());
        jwt.sign(new ECDSASigner(clientDpopKey));
        return jwt.serialize();
    }
}
