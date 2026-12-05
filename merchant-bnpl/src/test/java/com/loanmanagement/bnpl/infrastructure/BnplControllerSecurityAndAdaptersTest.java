package com.loanmanagement.bnpl.infrastructure;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.loanmanagement.bnpl.application.service.MerchantBnplService;
import com.loanmanagement.bnpl.infrastructure.adapter.funding.SimulatedInFamilyFundingAdapter;
import com.loanmanagement.bnpl.infrastructure.adapter.in.web.BnplController;
import com.loanmanagement.bnpl.infrastructure.adapter.in.web.BnplProblemAdvice;
import com.loanmanagement.bnpl.infrastructure.adapter.outbox.KafkaBnplOutboxAdapter;
import com.loanmanagement.bnpl.infrastructure.adapter.persistence.InMemoryBnplIdempotencyStore;
import com.loanmanagement.bnpl.infrastructure.adapter.persistence.InMemoryBnplLimitRepository;
import com.loanmanagement.bnpl.infrastructure.adapter.persistence.InMemoryBnplMandatePolicy;
import com.loanmanagement.bnpl.infrastructure.adapter.persistence.InMemoryBnplPurchaseRepository;
import com.loanmanagement.bnpl.infrastructure.security.BnplSecurityConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration;
import org.springframework.boot.autoconfigure.kafka.KafkaAutoConfiguration;
import org.springframework.boot.autoconfigure.orm.jpa.HibernateJpaAutoConfiguration;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(controllers = BnplController.class)
@ContextConfiguration(classes = BnplControllerSecurityAndAdaptersTest.TestApp.class)
class BnplControllerSecurityAndAdaptersTest {

    private static final String INTERACTION_ID = "550e8400-e29b-41d4-a716-446655440022";
    private static final String TRACEPARENT = "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01";
    private static final String VALID_DPOP = dpopProof();
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @SpringBootConfiguration
    @EnableAutoConfiguration(exclude = {
            DataSourceAutoConfiguration.class,
            HibernateJpaAutoConfiguration.class,
            KafkaAutoConfiguration.class
    })
    @Import({BnplController.class, BnplProblemAdvice.class, BnplSecurityConfig.class})
    static class TestApp {
        @Bean
        @SuppressWarnings("unchecked")
        KafkaTemplate<String, String> kafkaTemplate() {
            KafkaTemplate<String, String> mock = Mockito.mock(KafkaTemplate.class);
            when(mock.send(any(ProducerRecord.class))).thenReturn(CompletableFuture.completedFuture(null));
            return mock;
        }

        @Bean
        KafkaBnplOutboxAdapter outboxAdapter(KafkaTemplate<String, String> kafkaTemplate) {
            return new KafkaBnplOutboxAdapter(kafkaTemplate);
        }

        @Bean
        InMemoryBnplMandatePolicy mandatePolicy() {
            return new InMemoryBnplMandatePolicy(10_000_000L, 50_000_000L);
        }

        @Bean
        SimulatedInFamilyFundingAdapter fundingAdapter() {
            return new SimulatedInFamilyFundingAdapter();
        }

        @Bean
        MerchantBnplService merchantBnplService(
                KafkaBnplOutboxAdapter outboxAdapter,
                InMemoryBnplMandatePolicy mandatePolicy,
                SimulatedInFamilyFundingAdapter fundingAdapter) {
            return new MerchantBnplService(
                    new InMemoryBnplLimitRepository(),
                    new InMemoryBnplPurchaseRepository(),
                    fundingAdapter,
                    outboxAdapter,
                    new InMemoryBnplIdempotencyStore(),
                    mandatePolicy,
                    Clock.fixed(Instant.parse("2026-12-05T09:00:00Z"), ZoneOffset.UTC),
                    12,
                    3);
        }
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private KafkaTemplate<String, String> kafkaTemplate;

    @Autowired
    private InMemoryBnplMandatePolicy mandatePolicy;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void resetMocks() {
        Mockito.clearInvocations(kafkaTemplate);
    }

    @Test
    void executesFullBnplFlowWithFapiDpopRbacAndCloudEvents() throws Exception {
        String fullToken = dpopToken("lend.bnpl.read lend.bnpl.write lend.bnpl.collect");

        MvcResult limitRes = mockMvc.perform(post("/api/v1/bnpl/limits")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Authorization", "DPoP " + fullToken)
                        .header("DPoP", VALID_DPOP)
                        .header("X-FAPI-Interaction-ID", INTERACTION_ID)
                        .header("traceparent", TRACEPARENT)
                        .header("Idempotency-Key", "idem-http-bnpl-lim1")
                        .header("X-Agent-Mandate-ID", "MND-HTTP-BNPL")
                        .content("""
                                {"customerRef":"CUST-H1","merchantId":"MERCH-H1","approvedLimitMinorUnits":120000,"currency":"TRY","maxInstalments":12,"consentGranted":true}
                                """))
                .andExpect(status().isCreated())
                .andExpect(header().string("X-FAPI-Interaction-ID", INTERACTION_ID))
                .andExpect(header().string("traceparent", TRACEPARENT))
                .andExpect(jsonPath("$.availableMinorUnits").value(120000))
                .andReturn();

        String limitId = MAPPER.readTree(limitRes.getResponse().getContentAsString()).get("limitId").asText();

        mockMvc.perform(get("/api/v1/bnpl/limits/{limitId}", limitId)
                        .header("Authorization", "DPoP " + fullToken)
                        .header("DPoP", VALID_DPOP)
                        .header("X-FAPI-Interaction-ID", INTERACTION_ID)
                        .header("traceparent", TRACEPARENT))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.limitId").value(limitId));

        mockMvc.perform(post("/api/v1/bnpl/purchases")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Authorization", "DPoP " + fullToken)
                        .header("DPoP", VALID_DPOP)
                        .header("X-FAPI-Interaction-ID", INTERACTION_ID)
                        .header("traceparent", TRACEPARENT)
                        .header("Idempotency-Key", "idem-http-bnpl-pur1")
                        .header("X-Agent-Mandate-ID", "MND-HTTP-BNPL")
                        .content("""
                                {"limitId":"%s","orderId":"ORD-H1","amountMinorUnits":60000,"currency":"TRY","instalmentsCount":6,"fundingRail":"FAMILY_WALLET","fundingRef":"WAL-H1","purchaseDate":"2026-12-05"}
                                """.formatted(limitId)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.instalmentsCount").value(6));

        mockMvc.perform(post("/api/v1/bnpl/collections/run")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Authorization", "DPoP " + fullToken)
                        .header("DPoP", VALID_DPOP)
                        .header("X-FAPI-Interaction-ID", INTERACTION_ID)
                        .header("traceparent", TRACEPARENT)
                        .header("Idempotency-Key", "idem-http-bnpl-col1")
                        .header("X-Agent-Mandate-ID", "MND-HTTP-BNPL")
                        .content("""
                                {"asOfDate":"2027-01-05"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.collectedCount").value(1));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<ProducerRecord<String, String>> captor = ArgumentCaptor.forClass(ProducerRecord.class);
        verify(kafkaTemplate, Mockito.times(3)).send(captor.capture());
        ProducerRecord<String, String> last = captor.getAllValues().getLast();
        assertThat(last.topic()).isEqualTo("evt.bnpl.instalment.collected.v1");
        assertThat(new String(last.headers().lastHeader("ce_specversion").value(), StandardCharsets.UTF_8)).isEqualTo("1.0");
        assertThat(new String(last.headers().lastHeader("mandateid").value(), StandardCharsets.UTF_8)).isEqualTo("MND-HTTP-BNPL");
        JsonNode payload = MAPPER.readTree(last.value());
        assertThat(payload.get("amountMinorUnits").asLong()).isEqualTo(10_000L);
    }

    @Test
    void enforcesFailClosedFapi401Rbac403AndRequiredHeader400ProblemDetails() throws Exception {
        // 1. Missing Authorization -> 401 UNAUTHORIZED RFC 9457 ProblemDetails
        mockMvc.perform(get("/api/v1/bnpl/limits/BNPL-X")
                        .header("DPoP", VALID_DPOP)
                        .header("X-FAPI-Interaction-ID", INTERACTION_ID)
                        .header("traceparent", TRACEPARENT))
                .andExpect(status().isUnauthorized())
                .andExpect(content().contentType(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));

        // 2. Missing DPoP proof header when Authorization is DPoP -> 401 INVALID_DPOP_PROOF
        String readToken = dpopToken("lend.bnpl.read");
        mockMvc.perform(get("/api/v1/bnpl/limits/BNPL-X")
                        .header("Authorization", "DPoP " + readToken)
                        .header("X-FAPI-Interaction-ID", INTERACTION_ID)
                        .header("traceparent", TRACEPARENT))
                .andExpect(status().isUnauthorized())
                .andExpect(content().contentType(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("INVALID_DPOP_PROOF"));

        // 3. Valid token with read-only scope calling write endpoint -> 403 FORBIDDEN via @PreAuthorize
        mockMvc.perform(post("/api/v1/bnpl/limits")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Authorization", "DPoP " + readToken)
                        .header("DPoP", VALID_DPOP)
                        .header("X-FAPI-Interaction-ID", INTERACTION_ID)
                        .header("traceparent", TRACEPARENT)
                        .header("Idempotency-Key", "idem-http-rbac-4031")
                        .content("""
                                {"customerRef":"C1","merchantId":"M1","approvedLimitMinorUnits":10000,"currency":"TRY","maxInstalments":6,"consentGranted":true}
                                """))
                .andExpect(status().isForbidden())
                .andExpect(content().contentType(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("FORBIDDEN"));

        // 4. Missing or invalid X-FAPI-Interaction-ID / traceparent -> 400 INVALID_REQUEST
        mockMvc.perform(get("/api/v1/bnpl/limits/BNPL-X")
                        .header("Authorization", "DPoP " + readToken)
                        .header("DPoP", VALID_DPOP)
                        .header("X-FAPI-Interaction-ID", "not-a-uuid")
                        .header("traceparent", TRACEPARENT))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentType(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));

        mockMvc.perform(get("/api/v1/bnpl/limits/BNPL-X")
                        .header("Authorization", "DPoP " + readToken)
                        .header("DPoP", VALID_DPOP)
                        .header("X-FAPI-Interaction-ID", INTERACTION_ID))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentType(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));

        // 5. Revoked mandate -> 403 MANDATE_VIOLATION
        String writeToken = dpopToken("lend.bnpl.write lend.bnpl.read");
        mandatePolicy.revoke("MND-REVOKED-HTTP");
        mockMvc.perform(post("/api/v1/bnpl/limits")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Authorization", "DPoP " + writeToken)
                        .header("DPoP", VALID_DPOP)
                        .header("X-FAPI-Interaction-ID", INTERACTION_ID)
                        .header("traceparent", TRACEPARENT)
                        .header("Idempotency-Key", "idem-http-mnd-4031")
                        .header("X-Agent-Mandate-ID", "MND-REVOKED-HTTP")
                        .content("""
                                {"customerRef":"C1","merchantId":"M1","approvedLimitMinorUnits":10000,"currency":"TRY","maxInstalments":6,"consentGranted":true}
                                """))
                .andExpect(status().isForbidden())
                .andExpect(content().contentType(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("MANDATE_VIOLATION"));

        // 6. Unknown limit -> 404 BNPL_LIMIT_NOT_FOUND
        mockMvc.perform(get("/api/v1/bnpl/limits/BNPL-MISSING-404")
                        .header("Authorization", "DPoP " + readToken)
                        .header("DPoP", VALID_DPOP)
                        .header("X-FAPI-Interaction-ID", INTERACTION_ID)
                        .header("traceparent", TRACEPARENT))
                .andExpect(status().isNotFound())
                .andExpect(content().contentType(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("BNPL_LIMIT_NOT_FOUND"));
    }

    private static String dpopProof() {
        String h = Base64.getUrlEncoder().withoutPadding().encodeToString("{\"alg\":\"ES256\"}".getBytes(StandardCharsets.UTF_8));
        String p = Base64.getUrlEncoder().withoutPadding().encodeToString("{\"jti\":\"dpop-1\"}".getBytes(StandardCharsets.UTF_8));
        return h + "." + p + ".sig";
    }

    private static String dpopToken(String scope) {
        String header = Base64.getUrlEncoder().withoutPadding().encodeToString("{\"alg\":\"ES256\"}".getBytes(StandardCharsets.UTF_8));
        String payloadJson = "{\"sub\":\"agent-ln-j3\",\"scope\":\"" + scope + "\"}";
        String payload = Base64.getUrlEncoder().withoutPadding().encodeToString(payloadJson.getBytes(StandardCharsets.UTF_8));
        return header + "." + payload + ".sig";
    }
}
