package com.loanmanagement.marketplace.infrastructure;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.loanmanagement.marketplace.application.port.MarketplaceOutboxMessage;
import com.loanmanagement.marketplace.application.service.LoanMarketplaceService;
import com.loanmanagement.marketplace.infrastructure.adapter.bank.GarantiPartnerBankAdapter;
import com.loanmanagement.marketplace.infrastructure.adapter.bank.IsbankPartnerBankAdapter;
import com.loanmanagement.marketplace.infrastructure.adapter.bank.YapiKrediPartnerBankAdapter;
import com.loanmanagement.marketplace.infrastructure.adapter.in.web.LoanMarketplaceController;
import com.loanmanagement.marketplace.infrastructure.adapter.in.web.LoanMarketplaceProblemAdvice;
import com.loanmanagement.marketplace.infrastructure.adapter.outbox.KafkaMarketplaceOutboxAdapter;
import com.loanmanagement.marketplace.infrastructure.adapter.persistence.InMemoryDisbursementRepository;
import com.loanmanagement.marketplace.infrastructure.adapter.persistence.InMemoryMarketplaceIdempotencyStore;
import com.loanmanagement.marketplace.infrastructure.adapter.persistence.InMemoryMarketplaceMandatePolicy;
import com.loanmanagement.marketplace.infrastructure.adapter.persistence.InMemoryOfferSessionRepository;
import com.loanmanagement.marketplace.infrastructure.adapter.wallet.SimulatedFamilyWalletCreditAdapter;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.MediaType;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class LoanMarketplaceControllerAndAdaptersTest {

    private static final String INTERACTION_ID = "550e8400-e29b-41d4-a716-446655440011";
    private static final String TRACEPARENT = "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private KafkaTemplate<String, String> kafkaTemplate;
    private KafkaMarketplaceOutboxAdapter outboxAdapter;
    private InMemoryMarketplaceMandatePolicy mandatePolicy;
    private SimulatedFamilyWalletCreditAdapter walletAdapter;
    private MockMvc mockMvc;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        kafkaTemplate = mock(KafkaTemplate.class);
        when(kafkaTemplate.send(any(ProducerRecord.class))).thenReturn(CompletableFuture.completedFuture(null));
        outboxAdapter = new KafkaMarketplaceOutboxAdapter(kafkaTemplate);
        mandatePolicy = new InMemoryMarketplaceMandatePolicy(5_000_000L, 10_000_000L);
        walletAdapter = new SimulatedFamilyWalletCreditAdapter();

        LoanMarketplaceService service = new LoanMarketplaceService(
                List.of(
                        new GarantiPartnerBankAdapter(),
                        new YapiKrediPartnerBankAdapter(),
                        new IsbankPartnerBankAdapter()),
                new InMemoryOfferSessionRepository(),
                new InMemoryDisbursementRepository(),
                walletAdapter,
                outboxAdapter,
                new InMemoryMarketplaceIdempotencyStore(),
                mandatePolicy,
                Clock.fixed(Instant.parse("2026-12-05T08:00:00Z"), ZoneOffset.UTC),
                15);

        mockMvc = MockMvcBuilders.standaloneSetup(new LoanMarketplaceController(service))
                .setControllerAdvice(new LoanMarketplaceProblemAdvice())
                .build();
    }

    @Test
    void executesMultiLenderMarketplaceHttpFlowAndPublishesCloudEventsHeaders() throws Exception {
        MvcResult createRes = mockMvc.perform(post("/api/v1/loan-marketplace/offer-requests")
                        .contentType(MediaType.APPLICATION_JSON)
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

        mockMvc.perform(get("/api/v1/loan-marketplace/offer-requests/{requestId}", requestId)
                        .header("X-FAPI-Interaction-ID", INTERACTION_ID)
                        .header("traceparent", TRACEPARENT))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.requestId").value(requestId));

        mockMvc.perform(post("/api/v1/loan-marketplace/offer-requests/{requestId}/offers/{offerId}/accept", requestId, bestOfferId)
                        .contentType(MediaType.APPLICATION_JSON)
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

        mockMvc.perform(post("/api/v1/loan-marketplace/offer-requests/expire")
                        .header("X-FAPI-Interaction-ID", INTERACTION_ID)
                        .header("traceparent", TRACEPARENT)
                        .header("Idempotency-Key", "idem-http-sweep-01"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.expiredSessionsCount").value(0));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<ProducerRecord<String, String>> captor = ArgumentCaptor.forClass(ProducerRecord.class);
        verify(kafkaTemplate, times(5)).send(captor.capture());
        ProducerRecord<String, String> last = captor.getAllValues().getLast();
        assertThat(last.topic()).isEqualTo("evt.wallet.credited.v1");
        assertThat(new String(last.headers().lastHeader("ce_specversion").value(), StandardCharsets.UTF_8)).isEqualTo("1.0");
        assertThat(new String(last.headers().lastHeader("traceparent").value(), StandardCharsets.UTF_8)).isEqualTo(TRACEPARENT);
        assertThat(new String(last.headers().lastHeader("mandateid").value(), StandardCharsets.UTF_8)).isEqualTo("MND-MKT-1");
        assertThat(outboxAdapter.snapshot()).hasSize(5)
                .allSatisfy(msg -> assertThat(msg).extracting(MarketplaceOutboxMessage::ceId).isNotNull());
    }

    @Test
    void mapsRfc9457ProblemJsonErrorsAndWalletCreditCompensation() throws Exception {
        mockMvc.perform(get("/api/v1/loan-marketplace/offer-requests/{requestId}", "REQ-404")
                        .header("X-FAPI-Interaction-ID", INTERACTION_ID))
                .andExpect(status().isNotFound())
                .andExpect(content().contentType(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("OFFER_SESSION_NOT_FOUND"));

        mockMvc.perform(post("/api/v1/loan-marketplace/offer-requests")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("X-FAPI-Interaction-ID", INTERACTION_ID)
                        .header("Idempotency-Key", "idem-http-nc-00001")
                        .content("""
                                {"customerRef":"CUST-NC","walletId":"WAL-NC","requestedAmountMinorUnits":100000,"currency":"TRY","termMonths":6,"consentGranted":false}
                                """))
                .andExpect(status().isForbidden())
                .andExpect(content().contentType(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("CONSENT_REQUIRED"));

        walletAdapter.markWalletClosed("WAL-CLOSED-HTTP");
        MvcResult res = mockMvc.perform(post("/api/v1/loan-marketplace/offer-requests")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("X-FAPI-Interaction-ID", INTERACTION_ID)
                        .header("Idempotency-Key", "idem-http-comp-001")
                        .content("""
                                {"customerRef":"CUST-C","walletId":"WAL-CLOSED-HTTP","requestedAmountMinorUnits":200000,"currency":"TRY","termMonths":6,"consentGranted":true}
                                """))
                .andExpect(status().isCreated())
                .andReturn();

        String reqId = MAPPER.readTree(res.getResponse().getContentAsString()).get("requestId").asText();
        String offerId = MAPPER.readTree(res.getResponse().getContentAsString()).get("offers").get(0).get("offerId").asText();

        mockMvc.perform(post("/api/v1/loan-marketplace/offer-requests/{requestId}/offers/{offerId}/accept", reqId, offerId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("X-FAPI-Interaction-ID", INTERACTION_ID)
                        .header("Idempotency-Key", "idem-http-comp-acc1")
                        .content("""
                                {"humanApproved":true,"approverRef":"USR-C"}
                                """))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(content().contentType(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("WALLET_CREDIT_FAILED_COMPENSATED"));

        // Conflict when reusing same key with different payload
        mockMvc.perform(post("/api/v1/loan-marketplace/offer-requests")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("X-FAPI-Interaction-ID", INTERACTION_ID)
                        .header("Idempotency-Key", "idem-http-comp-001")
                        .content("""
                                {"customerRef":"CUST-OTHER","walletId":"WAL-CLOSED-HTTP","requestedAmountMinorUnits":200000,"currency":"TRY","termMonths":6,"consentGranted":true}
                                """))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("IDEMPOTENCY_CONFLICT"));

        mandatePolicy.revoke("MND-BLOCKED");
        mockMvc.perform(post("/api/v1/loan-marketplace/offer-requests")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("X-FAPI-Interaction-ID", INTERACTION_ID)
                        .header("Idempotency-Key", "idem-http-mnd-0001")
                        .header("X-Agent-Mandate-ID", "MND-BLOCKED")
                        .content("""
                                {"customerRef":"CUST-M","walletId":"WAL-M","requestedAmountMinorUnits":200000,"currency":"TRY","termMonths":6,"consentGranted":true}
                                """))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("MANDATE_VIOLATION"));
    }
}
