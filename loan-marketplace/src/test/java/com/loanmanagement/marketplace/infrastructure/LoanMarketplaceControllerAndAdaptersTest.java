package com.loanmanagement.marketplace.infrastructure;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.loanmanagement.marketplace.application.port.MarketplaceIdempotencyPort;
import com.loanmanagement.marketplace.application.port.MarketplaceMandatePort;
import com.loanmanagement.marketplace.application.port.MarketplaceOutboxMessage;
import com.loanmanagement.marketplace.application.port.MarketplaceOutboxPort;
import com.loanmanagement.marketplace.application.service.LoanMarketplaceService;
import com.loanmanagement.marketplace.contract.AsyncApiSchemaAssert;
import com.loanmanagement.marketplace.domain.port.DisbursementRepository;
import com.loanmanagement.marketplace.domain.port.FamilyWalletCreditPort;
import com.loanmanagement.marketplace.domain.port.OfferSessionRepository;
import com.loanmanagement.marketplace.domain.port.PartnerBankAdapterPort;
import com.loanmanagement.marketplace.infrastructure.adapter.bank.GarantiPartnerBankAdapter;
import com.loanmanagement.marketplace.infrastructure.adapter.bank.IsbankPartnerBankAdapter;
import com.loanmanagement.marketplace.infrastructure.adapter.bank.YapiKrediPartnerBankAdapter;
import com.loanmanagement.marketplace.infrastructure.adapter.in.web.LoanMarketplaceController;
import com.loanmanagement.marketplace.infrastructure.adapter.in.web.LoanMarketplaceProblemAdvice;
import com.loanmanagement.marketplace.infrastructure.adapter.in.web.security.LoanMarketplaceSecurityConfig;
import com.loanmanagement.marketplace.infrastructure.adapter.outbox.KafkaMarketplaceOutboxAdapter;
import com.loanmanagement.marketplace.infrastructure.adapter.persistence.InMemoryDisbursementRepository;
import com.loanmanagement.marketplace.infrastructure.adapter.persistence.InMemoryMarketplaceIdempotencyStore;
import com.loanmanagement.marketplace.infrastructure.adapter.persistence.InMemoryMarketplaceMandatePolicy;
import com.loanmanagement.marketplace.infrastructure.adapter.persistence.InMemoryOfferSessionRepository;
import com.loanmanagement.marketplace.infrastructure.adapter.wallet.SimulatedFamilyWalletCreditAdapter;
import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.ECDSASigner;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.Curve;
import com.nimbusds.jose.jwk.ECKey;
import com.nimbusds.jose.jwk.gen.ECKeyGenerator;
import com.nimbusds.jose.util.Base64URL;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.security.oauth2.jwt.BadJwtException;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.interfaces.RSAPublicKey;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(controllers = LoanMarketplaceController.class)
@ContextConfiguration(classes = {
        LoanMarketplaceControllerAndAdaptersTest.TestBootstrap.class,
        LoanMarketplaceControllerAndAdaptersTest.SecurityAndKafkaTestConfig.class,
        LoanMarketplaceSecurityConfig.class,
        LoanMarketplaceController.class,
        LoanMarketplaceProblemAdvice.class,
        KafkaMarketplaceOutboxAdapter.class,
        GarantiPartnerBankAdapter.class,
        IsbankPartnerBankAdapter.class,
        YapiKrediPartnerBankAdapter.class,
        InMemoryOfferSessionRepository.class,
        InMemoryDisbursementRepository.class,
        InMemoryMarketplaceIdempotencyStore.class,
        InMemoryMarketplaceMandatePolicy.class,
        SimulatedFamilyWalletCreditAdapter.class
})
class LoanMarketplaceControllerAndAdaptersTest {

    private static final String INTERACTION_ID = "550e8400-e29b-41d4-a716-446655440011";
    private static final String TRACEPARENT = "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private KafkaTemplate<String, String> kafkaTemplate;

    @Autowired
    private KafkaMarketplaceOutboxAdapter outboxAdapter;

    @Autowired
    private InMemoryMarketplaceMandatePolicy mandatePolicy;

    @Autowired
    private SimulatedFamilyWalletCreditAdapter walletAdapter;

    @Autowired
    private TestTokenFactory tokenFactory;

    @Autowired
    private AtomicReference<Instant> testNow;

    private AsyncApiSchemaAssert asyncApiAssert;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() throws Exception {
        testNow.set(Instant.parse("2026-12-05T08:00:00Z"));
        Mockito.reset(kafkaTemplate);
        when(kafkaTemplate.send(ArgumentMatchers.<ProducerRecord<String, String>>any()))
                .thenReturn(CompletableFuture.completedFuture(null));
        asyncApiAssert = AsyncApiSchemaAssert.loadFromRepo();
    }

    @Test
    void executesAllSixAsyncApiEventsAcrossHttpMarketplaceAcceptCompensateAndExpireFlows() throws Exception {
        String writeJwt = tokenFactory.issueAccessToken("lend.marketplace.write");
        String readJwt = tokenFactory.issueAccessToken("lend.marketplace.read");
        String createUrl = "http://localhost/api/v1/loan-marketplace/offer-requests";

        // 1. Happy path create + get + accept -> evt.ln.offer.received.v1, evt.ln.loan.disbursed.v1, evt.wallet.credited.v1
        MvcResult createRes = mockMvc.perform(post("/api/v1/loan-marketplace/offer-requests")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header(HttpHeaders.AUTHORIZATION, "DPoP " + writeJwt)
                        .header("DPoP", tokenFactory.createDpopProof("POST", createUrl, writeJwt))
                        .header("X-FAPI-Interaction-ID", INTERACTION_ID)
                        .header("traceparent", TRACEPARENT)
                        .header("Idempotency-Key", "idem-http-mkt-0001")
                        .header("X-Agent-Mandate-ID", "MND-MKT-1")
                        .content("""
                                {"customerRef":"CUST-HTTP-1","walletId":"WAL-HTTP-1","requestedAmountMinorUnits":1000000,"currency":"TRY","termMonths":12,"consentGranted":true,"dryRun":false}
                                """))
                .andExpect(status().isCreated())
                .andExpect(header().string("X-FAPI-Interaction-ID", INTERACTION_ID))
                .andExpect(header().string("traceparent", TRACEPARENT))
                .andExpect(jsonPath("$.status").value("OPEN"))
                .andExpect(jsonPath("$.offers.length()").value(3))
                .andReturn();

        JsonNode body = MAPPER.readTree(createRes.getResponse().getContentAsString());
        String requestId = body.get("requestId").asText();
        String bestOfferId = body.get("offers").get(0).get("offerId").asText();
        String secondOfferId = body.get("offers").get(1).get("offerId").asText();

        String getUrl = "http://localhost/api/v1/loan-marketplace/offer-requests/" + requestId;
        mockMvc.perform(get("/api/v1/loan-marketplace/offer-requests/{requestId}", requestId)
                        .header(HttpHeaders.AUTHORIZATION, "DPoP " + readJwt)
                        .header("DPoP", tokenFactory.createDpopProof("GET", getUrl, readJwt))
                        .header("X-FAPI-Interaction-ID", INTERACTION_ID)
                        .header("traceparent", TRACEPARENT))
                .andExpect(status().isOk())
                .andExpect(header().string("X-FAPI-Interaction-ID", INTERACTION_ID))
                .andExpect(header().string("traceparent", TRACEPARENT))
                .andExpect(jsonPath("$.requestId").value(requestId));

        String acceptUrl = "http://localhost/api/v1/loan-marketplace/offer-requests/" + requestId + "/offers/" + bestOfferId + "/accept";
        mockMvc.perform(post("/api/v1/loan-marketplace/offer-requests/{requestId}/offers/{offerId}/accept", requestId, bestOfferId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .header(HttpHeaders.AUTHORIZATION, "DPoP " + writeJwt)
                        .header("DPoP", tokenFactory.createDpopProof("POST", acceptUrl, writeJwt))
                        .header("X-FAPI-Interaction-ID", INTERACTION_ID)
                        .header("traceparent", TRACEPARENT)
                        .header("Idempotency-Key", "idem-http-acc-0001")
                        .header("X-Agent-Mandate-ID", "MND-MKT-1")
                        .content("""
                                {"humanApproved":true,"approverRef":"USR-HTTP-1"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("DISBURSED_TO_WALLET"))
                .andExpect(jsonPath("$.walletId").value("WAL-HTTP-1"));

        // Accepting a second offer in an already-accepted session must return HTTP 409 Conflict
        String secondAcceptUrl = "http://localhost/api/v1/loan-marketplace/offer-requests/" + requestId + "/offers/" + secondOfferId + "/accept";
        mockMvc.perform(post("/api/v1/loan-marketplace/offer-requests/{requestId}/offers/{offerId}/accept", requestId, secondOfferId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .header(HttpHeaders.AUTHORIZATION, "DPoP " + writeJwt)
                        .header("DPoP", tokenFactory.createDpopProof("POST", secondAcceptUrl, writeJwt))
                        .header("X-FAPI-Interaction-ID", INTERACTION_ID)
                        .header("traceparent", TRACEPARENT)
                        .header("Idempotency-Key", "idem-http-acc-0002")
                        .header("X-Agent-Mandate-ID", "MND-MKT-1")
                        .content("""
                                {"humanApproved":true,"approverRef":"USR-HTTP-1"}
                                """))
                .andExpect(status().isConflict())
                .andExpect(content().contentType(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("OFFER_ALREADY_ACCEPTED_CONFLICT"));

        // 2. Compensation flow -> wallet.credit.failed.v1 & evt.ln.loan.disbursement-compensated.v1 + idempotent 422 replay
        walletAdapter.markWalletClosed("WAL-CLOSED-HTTP");
        MvcResult compReq = mockMvc.perform(post("/api/v1/loan-marketplace/offer-requests")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header(HttpHeaders.AUTHORIZATION, "DPoP " + writeJwt)
                        .header("DPoP", tokenFactory.createDpopProof("POST", createUrl, writeJwt))
                        .header("X-FAPI-Interaction-ID", INTERACTION_ID)
                        .header("traceparent", TRACEPARENT)
                        .header("Idempotency-Key", "idem-http-comp-001")
                        .header("X-Agent-Mandate-ID", "MND-MKT-COMP")
                        .content("""
                                {"customerRef":"CUST-C","walletId":"WAL-CLOSED-HTTP","requestedAmountMinorUnits":200000,"currency":"TRY","termMonths":6,"consentGranted":true}
                                """))
                .andExpect(status().isCreated())
                .andReturn();
        String compReqId = MAPPER.readTree(compReq.getResponse().getContentAsString()).get("requestId").asText();
        String compOfferId = MAPPER.readTree(compReq.getResponse().getContentAsString()).get("offers").get(0).get("offerId").asText();
        String compAcceptUrl = "http://localhost/api/v1/loan-marketplace/offer-requests/" + compReqId + "/offers/" + compOfferId + "/accept";

        MvcResult firstComp = mockMvc.perform(post("/api/v1/loan-marketplace/offer-requests/{requestId}/offers/{offerId}/accept", compReqId, compOfferId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .header(HttpHeaders.AUTHORIZATION, "DPoP " + writeJwt)
                        .header("DPoP", tokenFactory.createDpopProof("POST", compAcceptUrl, writeJwt))
                        .header("X-FAPI-Interaction-ID", INTERACTION_ID)
                        .header("traceparent", TRACEPARENT)
                        .header("Idempotency-Key", "idem-http-comp-acc1")
                        .header("X-Agent-Mandate-ID", "MND-MKT-COMP")
                        .content("""
                                {"humanApproved":true,"approverRef":"USR-C"}
                                """))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(content().contentType(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("WALLET_CREDIT_FAILED_COMPENSATED"))
                .andReturn();

        MvcResult replayComp = mockMvc.perform(post("/api/v1/loan-marketplace/offer-requests/{requestId}/offers/{offerId}/accept", compReqId, compOfferId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .header(HttpHeaders.AUTHORIZATION, "DPoP " + writeJwt)
                        .header("DPoP", tokenFactory.createDpopProof("POST", compAcceptUrl, writeJwt))
                        .header("X-FAPI-Interaction-ID", INTERACTION_ID)
                        .header("traceparent", TRACEPARENT)
                        .header("Idempotency-Key", "idem-http-comp-acc1")
                        .header("X-Agent-Mandate-ID", "MND-MKT-COMP")
                        .content("""
                                {"humanApproved":true,"approverRef":"USR-C"}
                                """))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("WALLET_CREDIT_FAILED_COMPENSATED"))
                .andReturn();
        assertThat(MAPPER.readTree(replayComp.getResponse().getContentAsString()).get("compensationRef"))
                .isEqualTo(MAPPER.readTree(firstComp.getResponse().getContentAsString()).get("compensationRef"));

        MvcResult newKeyComp = mockMvc.perform(post("/api/v1/loan-marketplace/offer-requests/{requestId}/offers/{offerId}/accept", compReqId, compOfferId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .header(HttpHeaders.AUTHORIZATION, "DPoP " + writeJwt)
                        .header("DPoP", tokenFactory.createDpopProof("POST", compAcceptUrl, writeJwt))
                        .header("X-FAPI-Interaction-ID", INTERACTION_ID)
                        .header("traceparent", TRACEPARENT)
                        .header("Idempotency-Key", "idem-http-comp-acc2")
                        .header("X-Agent-Mandate-ID", "MND-MKT-COMP")
                        .content("""
                                {"humanApproved":true,"approverRef":"USR-C"}
                                """))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("WALLET_CREDIT_FAILED_COMPENSATED"))
                .andReturn();
        assertThat(MAPPER.readTree(newKeyComp.getResponse().getContentAsString()).get("compensationRef"))
                .isEqualTo(MAPPER.readTree(firstComp.getResponse().getContentAsString()).get("compensationRef"));
        assertThat(outboxAdapter.snapshot().stream()
                .filter(m -> "evt.ln.loan.disbursed.v1".equals(m.ceType()) && m.payloadJson().contains(compOfferId)))
                .isEmpty();

        // 3. Open session + advance 15 days + expire -> evt.ln.offer.expired.v1
        mockMvc.perform(post("/api/v1/loan-marketplace/offer-requests")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header(HttpHeaders.AUTHORIZATION, "DPoP " + writeJwt)
                        .header("DPoP", tokenFactory.createDpopProof("POST", createUrl, writeJwt))
                        .header("X-FAPI-Interaction-ID", INTERACTION_ID)
                        .header("traceparent", TRACEPARENT)
                        .header("Idempotency-Key", "idem-http-exp-0001")
                        .content("""
                                {"customerRef":"CUST-EXP-HTTP","walletId":"WAL-EXP-HTTP","requestedAmountMinorUnits":300000,"currency":"TRY","termMonths":6,"consentGranted":true}
                                """))
                .andExpect(status().isCreated());

        testNow.set(testNow.get().plus(Duration.ofDays(15)).plusSeconds(10));
        String expireUrl = "http://localhost/api/v1/loan-marketplace/offer-requests/expire";
        mockMvc.perform(post("/api/v1/loan-marketplace/offer-requests/expire")
                        .header(HttpHeaders.AUTHORIZATION, "DPoP " + writeJwt)
                        .header("DPoP", tokenFactory.createDpopProof("POST", expireUrl, writeJwt))
                        .header("X-FAPI-Interaction-ID", INTERACTION_ID)
                        .header("traceparent", TRACEPARENT)
                        .header("Idempotency-Key", "idem-http-sweep-01"))
                .andExpect(status().isOk())
                .andExpect(header().string("X-FAPI-Interaction-ID", INTERACTION_ID))
                .andExpect(header().string("traceparent", TRACEPARENT))
                .andExpect(jsonPath("$.expiredSessionsCount").value(1))
                .andExpect(jsonPath("$.expiredOffersCount").value(3));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<ProducerRecord<String, String>> captor = ArgumentCaptor.forClass(ProducerRecord.class);
        verify(kafkaTemplate, atLeastOnce()).send(captor.capture());
        List<ProducerRecord<String, String>> sentRecords = captor.getAllValues();

        Set<String> seenTopics = new HashSet<>();
        for (ProducerRecord<String, String> record : sentRecords) {
            seenTopics.add(record.topic());
            asyncApiAssert.assertMatchesProducerRecord(record, false);
        }
        assertThat(seenTopics).containsExactlyInAnyOrder(
                "evt.ln.offer.received.v1",
                "evt.ln.offer.expired.v1",
                "evt.ln.loan.disbursed.v1",
                "evt.wallet.credited.v1",
                "wallet.credit.failed.v1",
                "evt.ln.loan.disbursement-compensated.v1");
        assertThat(outboxAdapter.snapshot()).isNotEmpty()
                .allSatisfy(msg -> assertThat(msg).extracting(MarketplaceOutboxMessage::ceId).isNotNull());
    }

    @Test
    void mapsRfc9457ErrorsWithBearerPlusDpopAndMandateRevocation() throws Exception {
        String readJwt = tokenFactory.issueAccessToken("lend.marketplace.read");
        String writeJwt = tokenFactory.issueAccessToken("lend.marketplace.write");
        String createUrl = "http://localhost/api/v1/loan-marketplace/offer-requests";

        mockMvc.perform(get("/api/v1/loan-marketplace/offer-requests/{requestId}", "REQ-404")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + readJwt)
                        .header("DPoP", tokenFactory.createDpopProof("GET", "http://localhost/api/v1/loan-marketplace/offer-requests/REQ-404", readJwt))
                        .header("X-FAPI-Interaction-ID", INTERACTION_ID))
                .andExpect(status().isNotFound())
                .andExpect(content().contentType(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("OFFER_SESSION_NOT_FOUND"));

        mockMvc.perform(post("/api/v1/loan-marketplace/offer-requests")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header(HttpHeaders.AUTHORIZATION, "DPoP " + writeJwt)
                        .header("DPoP", tokenFactory.createDpopProof("POST", createUrl, writeJwt))
                        .header("X-FAPI-Interaction-ID", INTERACTION_ID)
                        .header("Idempotency-Key", "idem-http-nc-00001")
                        .content("""
                                {"customerRef":"CUST-NC","walletId":"WAL-NC","requestedAmountMinorUnits":100000,"currency":"TRY","termMonths":6,"consentGranted":false}
                                """))
                .andExpect(status().isForbidden())
                .andExpect(content().contentType(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("CONSENT_REQUIRED"));

        mockMvc.perform(post("/api/v1/loan-marketplace/offer-requests")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header(HttpHeaders.AUTHORIZATION, "DPoP " + writeJwt)
                        .header("DPoP", tokenFactory.createDpopProof("POST", createUrl, writeJwt))
                        .header("X-FAPI-Interaction-ID", INTERACTION_ID)
                        .header("Idempotency-Key", "idem-http-conf-001")
                        .content("""
                                {"customerRef":"CUST-A","walletId":"WAL-A","requestedAmountMinorUnits":200000,"currency":"TRY","termMonths":6,"consentGranted":true,"dryRun":true}
                                """))
                .andExpect(status().isCreated());

        mockMvc.perform(post("/api/v1/loan-marketplace/offer-requests")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header(HttpHeaders.AUTHORIZATION, "DPoP " + writeJwt)
                        .header("DPoP", tokenFactory.createDpopProof("POST", createUrl, writeJwt))
                        .header("X-FAPI-Interaction-ID", INTERACTION_ID)
                        .header("Idempotency-Key", "idem-http-conf-001")
                        .content("""
                                {"customerRef":"CUST-B","walletId":"WAL-A","requestedAmountMinorUnits":200000,"currency":"TRY","termMonths":6,"consentGranted":true}
                                """))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("IDEMPOTENCY_CONFLICT"));

        mandatePolicy.revoke("MND-BLOCKED");
        mockMvc.perform(post("/api/v1/loan-marketplace/offer-requests")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header(HttpHeaders.AUTHORIZATION, "DPoP " + writeJwt)
                        .header("DPoP", tokenFactory.createDpopProof("POST", createUrl, writeJwt))
                        .header("X-FAPI-Interaction-ID", INTERACTION_ID)
                        .header("Idempotency-Key", "idem-http-mnd-0001")
                        .header("X-Agent-Mandate-ID", "MND-BLOCKED")
                        .content("""
                                {"customerRef":"CUST-M","walletId":"WAL-M","requestedAmountMinorUnits":200000,"currency":"TRY","termMonths":6,"consentGranted":true}
                                """))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("MANDATE_VIOLATION"));
    }

    @Test
    void enforcesRuntimeDpopAuthPreAuthorizeScopesUuidInteractionIdAndOpenApiValidation() throws Exception {
        String writeJwt = tokenFactory.issueAccessToken("lend.marketplace.write");
        String readJwt = tokenFactory.issueAccessToken("lend.marketplace.read");
        String createUrl = "http://localhost/api/v1/loan-marketplace/offer-requests";
        String getUrl = "http://localhost/api/v1/loan-marketplace/offer-requests/REQ-404";
        String validBody = """
                {"customerRef":"CUST-SEC","walletId":"WAL-SEC","requestedAmountMinorUnits":100000,"currency":"TRY","termMonths":6,"consentGranted":true}
                """;

        // 401: Missing Authorization
        mockMvc.perform(post("/api/v1/loan-marketplace/offer-requests")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("X-FAPI-Interaction-ID", INTERACTION_ID)
                        .header("Idempotency-Key", "idem-http-sec-0001")
                        .content(validBody))
                .andExpect(status().isUnauthorized())
                .andExpect(content().contentType(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));

        // 401: Invalid Authorization JWT + multiple Authorization headers + unsupported scheme
        mockMvc.perform(post("/api/v1/loan-marketplace/offer-requests")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header(HttpHeaders.AUTHORIZATION, "DPoP invalid.jwt.value")
                        .header("DPoP", tokenFactory.createDpopProof("POST", createUrl, writeJwt))
                        .header("X-FAPI-Interaction-ID", INTERACTION_ID)
                        .header("Idempotency-Key", "idem-http-sec-0002")
                        .content(validBody))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/v1/loan-marketplace/offer-requests/REQ-1")
                        .header(HttpHeaders.AUTHORIZATION, "DPoP " + readJwt)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + readJwt)
                        .header("X-FAPI-Interaction-ID", INTERACTION_ID))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/v1/loan-marketplace/offer-requests/REQ-1")
                        .header(HttpHeaders.AUTHORIZATION, "Basic dXNlcjpwYXNz")
                        .header("X-FAPI-Interaction-ID", INTERACTION_ID))
                .andExpect(status().isUnauthorized());

        // 401: Missing or duplicate DPoP proof header
        mockMvc.perform(post("/api/v1/loan-marketplace/offer-requests")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header(HttpHeaders.AUTHORIZATION, "DPoP " + writeJwt)
                        .header("X-FAPI-Interaction-ID", INTERACTION_ID)
                        .header("Idempotency-Key", "idem-http-sec-0003")
                        .content(validBody))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/v1/loan-marketplace/offer-requests/REQ-404")
                        .header(HttpHeaders.AUTHORIZATION, "DPoP " + readJwt)
                        .header("DPoP", tokenFactory.createDpopProof("GET", getUrl, readJwt))
                        .header("DPoP", tokenFactory.createDpopProof("GET", getUrl, readJwt))
                        .header("X-FAPI-Interaction-ID", INTERACTION_ID))
                .andExpect(status().isUnauthorized());

        // 401: DPoP negative checks (wrong htu, wrong htm, wrong typ, HS256 alg, wrong ath, stale iat, wrong cnf.jkt, replayed jti)
        mockMvc.perform(post("/api/v1/loan-marketplace/offer-requests")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header(HttpHeaders.AUTHORIZATION, "DPoP " + writeJwt)
                        .header("DPoP", tokenFactory.createDpopProof("POST", "http://localhost/wrong-path", writeJwt))
                        .header("X-FAPI-Interaction-ID", INTERACTION_ID)
                        .header("Idempotency-Key", "idem-http-sec-0004")
                        .content(validBody))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(post("/api/v1/loan-marketplace/offer-requests")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header(HttpHeaders.AUTHORIZATION, "DPoP " + writeJwt)
                        .header("DPoP", tokenFactory.createDpopProof("GET", createUrl, writeJwt))
                        .header("X-FAPI-Interaction-ID", INTERACTION_ID)
                        .header("Idempotency-Key", "idem-http-sec-0004")
                        .content(validBody))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/v1/loan-marketplace/offer-requests/REQ-404")
                        .header(HttpHeaders.AUTHORIZATION, "DPoP " + readJwt)
                        .header("DPoP", tokenFactory.createWrongTypDpopProof("GET", getUrl, readJwt))
                        .header("X-FAPI-Interaction-ID", INTERACTION_ID))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/v1/loan-marketplace/offer-requests/REQ-404")
                        .header(HttpHeaders.AUTHORIZATION, "DPoP " + readJwt)
                        .header("DPoP", tokenFactory.createSymmetricDpopProof("GET", getUrl, readJwt))
                        .header("X-FAPI-Interaction-ID", INTERACTION_ID))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/v1/loan-marketplace/offer-requests/REQ-404")
                        .header(HttpHeaders.AUTHORIZATION, "DPoP " + readJwt)
                        .header("DPoP", tokenFactory.createDpopProof("GET", getUrl, writeJwt))
                        .header("X-FAPI-Interaction-ID", INTERACTION_ID))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/v1/loan-marketplace/offer-requests/REQ-404")
                        .header(HttpHeaders.AUTHORIZATION, "DPoP " + readJwt)
                        .header("DPoP", tokenFactory.createStaleDpopProof("GET", getUrl, readJwt))
                        .header("X-FAPI-Interaction-ID", INTERACTION_ID))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/v1/loan-marketplace/offer-requests/REQ-404")
                        .header(HttpHeaders.AUTHORIZATION, "DPoP " + readJwt)
                        .header("DPoP", tokenFactory.createMismatchedKeyDpopProof("GET", getUrl, readJwt))
                        .header("X-FAPI-Interaction-ID", INTERACTION_ID))
                .andExpect(status().isUnauthorized());

        String singleUseProof = tokenFactory.createDpopProof("GET", getUrl, readJwt);
        mockMvc.perform(get("/api/v1/loan-marketplace/offer-requests/REQ-404")
                        .header(HttpHeaders.AUTHORIZATION, "DPoP " + readJwt)
                        .header("DPoP", singleUseProof)
                        .header("X-FAPI-Interaction-ID", INTERACTION_ID))
                .andExpect(status().isNotFound());
        mockMvc.perform(get("/api/v1/loan-marketplace/offer-requests/REQ-404")
                        .header(HttpHeaders.AUTHORIZATION, "DPoP " + readJwt)
                        .header("DPoP", singleUseProof)
                        .header("X-FAPI-Interaction-ID", INTERACTION_ID))
                .andExpect(status().isUnauthorized());

        // 403: Missing scopes on POST / GET / POST expire
        mockMvc.perform(post("/api/v1/loan-marketplace/offer-requests")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header(HttpHeaders.AUTHORIZATION, "DPoP " + readJwt)
                        .header("DPoP", tokenFactory.createDpopProof("POST", createUrl, readJwt))
                        .header("X-FAPI-Interaction-ID", INTERACTION_ID)
                        .header("Idempotency-Key", "idem-http-sec-0005")
                        .content(validBody))
                .andExpect(status().isForbidden())
                .andExpect(content().contentType(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("FORBIDDEN"));
        mockMvc.perform(post("/api/v1/loan-marketplace/offer-requests/expire")
                        .header(HttpHeaders.AUTHORIZATION, "DPoP " + readJwt)
                        .header("DPoP", tokenFactory.createDpopProof("POST", "http://localhost/api/v1/loan-marketplace/offer-requests/expire", readJwt))
                        .header("X-FAPI-Interaction-ID", INTERACTION_ID)
                        .header("Idempotency-Key", "idem-http-sec-exp01"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN"));
        mockMvc.perform(get("/api/v1/loan-marketplace/offer-requests/REQ-404")
                        .header(HttpHeaders.AUTHORIZATION, "DPoP " + writeJwt)
                        .header("DPoP", tokenFactory.createDpopProof("GET", getUrl, writeJwt))
                        .header("X-FAPI-Interaction-ID", INTERACTION_ID))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN"));

        // 400: Non-UUID X-FAPI-Interaction-ID
        mockMvc.perform(get("/api/v1/loan-marketplace/offer-requests/REQ-404")
                        .header(HttpHeaders.AUTHORIZATION, "DPoP " + readJwt)
                        .header("DPoP", tokenFactory.createDpopProof("GET", getUrl, readJwt))
                        .header("X-FAPI-Interaction-ID", "not-a-valid-uuid"))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentType(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));

        // 400: OpenAPI @Valid & strict schema checks (amount < 10000, termMonths out of 3..36, currency pattern, unknown field, missing required field, short approverRef)
        mockMvc.perform(post("/api/v1/loan-marketplace/offer-requests")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header(HttpHeaders.AUTHORIZATION, "DPoP " + writeJwt)
                        .header("DPoP", tokenFactory.createDpopProof("POST", createUrl, writeJwt))
                        .header("X-FAPI-Interaction-ID", INTERACTION_ID)
                        .header("Idempotency-Key", "idem-http-sec-0006")
                        .content("""
                                {"customerRef":"CUST-SEC","walletId":"WAL-SEC","requestedAmountMinorUnits":9999,"currency":"TRY","termMonths":6,"consentGranted":true}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
        mockMvc.perform(post("/api/v1/loan-marketplace/offer-requests")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header(HttpHeaders.AUTHORIZATION, "DPoP " + writeJwt)
                        .header("DPoP", tokenFactory.createDpopProof("POST", createUrl, writeJwt))
                        .header("X-FAPI-Interaction-ID", INTERACTION_ID)
                        .header("Idempotency-Key", "idem-http-sec-0007")
                        .content("""
                                {"customerRef":"CUST-SEC","walletId":"WAL-SEC","requestedAmountMinorUnits":100000,"currency":"try","termMonths":2,"consentGranted":true}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
        mockMvc.perform(post("/api/v1/loan-marketplace/offer-requests")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header(HttpHeaders.AUTHORIZATION, "DPoP " + writeJwt)
                        .header("DPoP", tokenFactory.createDpopProof("POST", createUrl, writeJwt))
                        .header("X-FAPI-Interaction-ID", INTERACTION_ID)
                        .header("Idempotency-Key", "idem-http-sec-0008")
                        .content("""
                                {"customerRef":"CUST-SEC","walletId":"WAL-SEC","requestedAmountMinorUnits":100000,"currency":"TRY","termMonths":6,"consentGranted":true,"extraField":true}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
        mockMvc.perform(post("/api/v1/loan-marketplace/offer-requests")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header(HttpHeaders.AUTHORIZATION, "DPoP " + writeJwt)
                        .header("DPoP", tokenFactory.createDpopProof("POST", createUrl, writeJwt))
                        .header("X-FAPI-Interaction-ID", INTERACTION_ID)
                        .header("Idempotency-Key", "idem-http-sec-0009")
                        .content("""
                                {"customerRef":"CUST-SEC","walletId":"WAL-SEC","currency":"TRY","termMonths":6,"consentGranted":true}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
        String acceptUrl = "http://localhost/api/v1/loan-marketplace/offer-requests/REQ-1/offers/OFR-1/accept";
        mockMvc.perform(post("/api/v1/loan-marketplace/offer-requests/REQ-1/offers/OFR-1/accept")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header(HttpHeaders.AUTHORIZATION, "DPoP " + writeJwt)
                        .header("DPoP", tokenFactory.createDpopProof("POST", acceptUrl, writeJwt))
                        .header("X-FAPI-Interaction-ID", INTERACTION_ID)
                        .header("Idempotency-Key", "idem-http-sec-0010")
                        .content("""
                                {"humanApproved":true,"approverRef":"A"}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));

        // Default fail-closed JwtDecoder rejects tokens when no host JwtDecoder bean is provided
        JwtDecoder failClosed = new LoanMarketplaceSecurityConfig().failClosedJwtDecoder();
        assertThatThrownBy(() -> failClosed.decode(writeJwt)).isInstanceOf(BadJwtException.class);
    }

    @Test
    @SuppressWarnings("unchecked")
    void kafkaOutboxAdapterPropagatesBrokerPublishFailureAndTimeout() {
        KafkaTemplate<String, String> failingTemplate = mock(KafkaTemplate.class);
        when(failingTemplate.send(any(ProducerRecord.class)))
                .thenReturn(CompletableFuture.failedFuture(new RuntimeException("broker down")));
        KafkaMarketplaceOutboxAdapter failingAdapter = new KafkaMarketplaceOutboxAdapter(failingTemplate, Duration.ofMillis(200));

        MarketplaceOutboxMessage msg = new MarketplaceOutboxMessage(
                UUID.randomUUID().toString(),
                "evt.ln.offer.received.v1",
                "1.0",
                "urn:bank:svc-ln-loan-marketplace:lend",
                Instant.now(),
                TRACEPARENT,
                null,
                "REQ-FAIL",
                "{}");

        assertThatThrownBy(() -> failingAdapter.enqueue(msg))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Kafka publish failed");
        assertThat(failingAdapter.snapshot()).isEmpty();

        KafkaTemplate<String, String> hangingTemplate = mock(KafkaTemplate.class);
        when(hangingTemplate.send(any(ProducerRecord.class))).thenReturn(new CompletableFuture<>());
        KafkaMarketplaceOutboxAdapter timeoutAdapter = new KafkaMarketplaceOutboxAdapter(hangingTemplate, Duration.ofMillis(20));
        assertThatThrownBy(() -> timeoutAdapter.enqueue(msg))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Timed out");
    }

    @SpringBootConfiguration
    static class TestBootstrap {
    }

    @TestConfiguration
    @Import(TestTokenFactory.class)
    static class SecurityAndKafkaTestConfig {

        @Bean
        AtomicReference<Instant> testNow() {
            return new AtomicReference<>(Instant.parse("2026-12-05T08:00:00Z"));
        }

        @Bean
        LoanMarketplaceService loanMarketplaceService(
                List<PartnerBankAdapterPort> partnerBankAdapters,
                OfferSessionRepository offerSessionRepository,
                DisbursementRepository disbursementRepository,
                FamilyWalletCreditPort familyWalletCreditPort,
                MarketplaceOutboxPort outboxPort,
                MarketplaceIdempotencyPort idempotencyPort,
                MarketplaceMandatePort mandatePort,
                AtomicReference<Instant> testNow) {
            Clock mutableClock = new Clock() {
                @Override
                public ZoneOffset getZone() {
                    return ZoneOffset.UTC;
                }

                @Override
                public Clock withZone(java.time.ZoneId zone) {
                    return this;
                }

                @Override
                public Instant instant() {
                    return testNow.get();
                }
            };
            return new LoanMarketplaceService(
                    partnerBankAdapters,
                    offerSessionRepository,
                    disbursementRepository,
                    familyWalletCreditPort,
                    outboxPort,
                    idempotencyPort,
                    mandatePort,
                    mutableClock,
                    15);
        }

        @Bean
        @SuppressWarnings("unchecked")
        KafkaTemplate<String, String> kafkaTemplate() {
            return mock(KafkaTemplate.class);
        }

        @Bean
        KeyPair testRsaKeyPair() throws Exception {
            KeyPairGenerator gen = KeyPairGenerator.getInstance("RSA");
            gen.initialize(2048);
            return gen.generateKeyPair();
        }

        @Bean
        JwtDecoder jwtDecoder(KeyPair testRsaKeyPair) {
            return NimbusJwtDecoder.withPublicKey((RSAPublicKey) testRsaKeyPair.getPublic()).build();
        }
    }

    static class TestTokenFactory {

        private final KeyPair rsaKeyPair;
        private final ECKey dpopKey;
        private final ECKey alternateDpopKey;

        TestTokenFactory(KeyPair rsaKeyPair) throws Exception {
            this.rsaKeyPair = rsaKeyPair;
            this.dpopKey = new ECKeyGenerator(Curve.P_256).keyID("dpop-test-key").generate();
            this.alternateDpopKey = new ECKeyGenerator(Curve.P_256).keyID("dpop-other-key").generate();
        }

        String issueAccessToken(String scope) throws Exception {
            Instant now = Instant.now();
            JWTClaimsSet claims = new JWTClaimsSet.Builder()
                    .subject("svc-marketplace-client")
                    .issuer("https://auth.fintechbankx.internal")
                    .issueTime(Date.from(now))
                    .expirationTime(Date.from(now.plusSeconds(300)))
                    .claim("scope", scope)
                    .claim("cnf", Map.of("jkt", dpopKey.computeThumbprint().toString()))
                    .build();
            SignedJWT jwt = new SignedJWT(new JWSHeader(JWSAlgorithm.RS256), claims);
            jwt.sign(new RSASSASigner(rsaKeyPair.getPrivate()));
            return jwt.serialize();
        }

        String createDpopProof(String htm, String htu, String accessToken) throws Exception {
            return signEcDpop(dpopKey, "dpop+jwt", htm, htu, accessToken, Instant.now());
        }

        String createWrongTypDpopProof(String htm, String htu, String accessToken) throws Exception {
            return signEcDpop(dpopKey, "JWT", htm, htu, accessToken, Instant.now());
        }

        String createStaleDpopProof(String htm, String htu, String accessToken) throws Exception {
            return signEcDpop(dpopKey, "dpop+jwt", htm, htu, accessToken, Instant.now().minusSeconds(300));
        }

        String createMismatchedKeyDpopProof(String htm, String htu, String accessToken) throws Exception {
            return signEcDpop(alternateDpopKey, "dpop+jwt", htm, htu, accessToken, Instant.now());
        }

        String createSymmetricDpopProof(String htm, String htu, String accessToken) throws Exception {
            String ath = sha256Base64Url(accessToken);
            JWSHeader header = new JWSHeader.Builder(JWSAlgorithm.HS256)
                    .type(new JOSEObjectType("dpop+jwt"))
                    .jwk(dpopKey.toPublicJWK())
                    .build();
            JWTClaimsSet claims = new JWTClaimsSet.Builder()
                    .jwtID(UUID.randomUUID().toString())
                    .issueTime(new Date())
                    .claim("htm", htm)
                    .claim("htu", htu)
                    .claim("ath", ath)
                    .build();
            SignedJWT proof = new SignedJWT(header, claims);
            proof.sign(new MACSigner("0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.UTF_8)));
            return proof.serialize();
        }

        private static String signEcDpop(
                ECKey signingKey,
                String typ,
                String htm,
                String htu,
                String accessToken,
                Instant issuedAt) throws Exception {
            JWSHeader header = new JWSHeader.Builder(JWSAlgorithm.ES256)
                    .type(new JOSEObjectType(typ))
                    .jwk(signingKey.toPublicJWK())
                    .build();
            JWTClaimsSet claims = new JWTClaimsSet.Builder()
                    .jwtID(UUID.randomUUID().toString())
                    .issueTime(Date.from(issuedAt))
                    .claim("htm", htm)
                    .claim("htu", htu)
                    .claim("ath", sha256Base64Url(accessToken))
                    .build();
            SignedJWT proof = new SignedJWT(header, claims);
            proof.sign(new ECDSASigner(signingKey));
            return proof.serialize();
        }

        private static String sha256Base64Url(String raw) throws Exception {
            byte[] athDigest = MessageDigest.getInstance("SHA-256")
                    .digest(raw.getBytes(StandardCharsets.US_ASCII));
            return Base64URL.encode(athDigest).toString();
        }
    }
}
