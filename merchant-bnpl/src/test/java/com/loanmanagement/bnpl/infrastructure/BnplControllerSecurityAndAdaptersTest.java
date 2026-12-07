package com.loanmanagement.bnpl.infrastructure;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.loanmanagement.bnpl.application.service.MerchantBnplService;
import com.loanmanagement.bnpl.infrastructure.adapter.funding.SimulatedInFamilyFundingAdapter;
import com.loanmanagement.bnpl.infrastructure.adapter.in.web.BnplController;
import com.loanmanagement.bnpl.infrastructure.adapter.in.web.BnplProblemAdvice;
import com.loanmanagement.bnpl.infrastructure.adapter.outbox.KafkaBnplOutboxAdapter;
import com.loanmanagement.bnpl.infrastructure.adapter.persistence.InMemoryBnplCollectionLedger;
import com.loanmanagement.bnpl.infrastructure.adapter.persistence.InMemoryBnplIdempotencyStore;
import com.loanmanagement.bnpl.infrastructure.adapter.persistence.InMemoryBnplLimitRepository;
import com.loanmanagement.bnpl.infrastructure.adapter.persistence.InMemoryBnplMandatePolicy;
import com.loanmanagement.bnpl.infrastructure.adapter.persistence.InMemoryBnplPurchaseRepository;
import com.loanmanagement.bnpl.infrastructure.security.BnplSecurityConfig;
import com.loanmanagement.bnpl.infrastructure.security.Fapi2DpopAuthenticationFilter;
import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.JWSSigner;
import com.nimbusds.jose.crypto.ECDSASigner;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.Curve;
import com.nimbusds.jose.jwk.ECKey;
import com.nimbusds.jose.jwk.JWK;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.source.ImmutableJWKSet;
import com.nimbusds.jose.jwk.source.JWKSource;
import com.nimbusds.jose.proc.SecurityContext;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.PlainJWT;
import com.nimbusds.jwt.SignedJWT;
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
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.interfaces.ECPrivateKey;
import java.security.interfaces.ECPublicKey;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(controllers = BnplController.class)
@ContextConfiguration(classes = BnplControllerSecurityAndAdaptersTest.TestApp.class)
class BnplControllerSecurityAndAdaptersTest {

    private static final Instant FIXED_NOW = Instant.parse("2026-12-05T09:00:00Z");
    private static final Clock FIXED_CLOCK = Clock.fixed(FIXED_NOW, ZoneOffset.UTC);
    private static final String ISSUER = "https://auth.fintechbankx.internal";
    private static final String AUDIENCE = "https://api.fintechbankx.internal";
    private static final String INTERACTION_ID = "550e8400-e29b-41d4-a716-446655440022";
    private static final String TRACEPARENT = "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final ECKey ISSUER_EC_KEY = generateEcKey("issuer-es256");
    private static final RSAKey ISSUER_RSA_KEY = generateRsaKey("issuer-rs256");
    private static final ECKey CLIENT_DPOP_EC_KEY = generateEcKey("client-dpop-ec");
    private static final RSAKey CLIENT_DPOP_RSA_KEY = generateRsaKey("client-dpop-rsa");
    private static final ECKey UNTRUSTED_EC_KEY = generateEcKey("untrusted-ec");

    @SpringBootConfiguration
    @EnableAutoConfiguration(exclude = {
            DataSourceAutoConfiguration.class,
            HibernateJpaAutoConfiguration.class,
            KafkaAutoConfiguration.class
    })
    @Import({BnplController.class, BnplProblemAdvice.class, BnplSecurityConfig.class})
    static class TestApp {
        @Bean
        Clock clock() {
            return FIXED_CLOCK;
        }

        @Bean
        JWKSource<SecurityContext> jwkSource() {
            return new ImmutableJWKSet<>(new JWKSet(List.of(
                    ISSUER_EC_KEY.toPublicJWK(),
                    ISSUER_RSA_KEY.toPublicJWK())));
        }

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
        InMemoryBnplCollectionLedger collectionLedger() {
            return new InMemoryBnplCollectionLedger();
        }

        @Bean
        MerchantBnplService merchantBnplService(
                KafkaBnplOutboxAdapter outboxAdapter,
                InMemoryBnplMandatePolicy mandatePolicy,
                SimulatedInFamilyFundingAdapter fundingAdapter,
                InMemoryBnplCollectionLedger collectionLedger,
                Clock clock) {
            return new MerchantBnplService(
                    new InMemoryBnplLimitRepository(),
                    new InMemoryBnplPurchaseRepository(),
                    fundingAdapter,
                    outboxAdapter,
                    new InMemoryBnplIdempotencyStore(clock),
                    mandatePolicy,
                    collectionLedger,
                    org.springframework.transaction.support.TransactionOperations.withoutTransaction(),
                    clock,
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
    void resetMocks() {
        Mockito.clearInvocations((Object) kafkaTemplate);
    }

    @Test
    void executesFullBnplFlowWithSignedFapi2JwtDpopRbacAndCloudEvents() throws Exception {
        String fullToken = signedAccessToken("lend.bnpl.read lend.bnpl.write lend.bnpl.collect");

        MvcResult limitRes = mockMvc.perform(post("/api/v1/bnpl/limits")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Authorization", "DPoP " + fullToken)
                        .header("DPoP", signedDpopProof("POST", "http://localhost/api/v1/bnpl/limits", fullToken))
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
                        .header("DPoP", signedDpopProof("GET", "http://localhost/api/v1/bnpl/limits/" + limitId, fullToken))
                        .header("X-FAPI-Interaction-ID", INTERACTION_ID)
                        .header("traceparent", TRACEPARENT))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.limitId").value(limitId));

        // Also accept RS256-signed JWT + RS256 DPoP proof
        String rsaToken = signJwt(
                ISSUER_RSA_KEY, JWSAlgorithm.RS256, JOSEObjectType.JWT,
                ISSUER, AUDIENCE, "agent-rsa", "lend.bnpl.read",
                FIXED_NOW, FIXED_NOW.plusSeconds(300), FIXED_NOW,
                CLIENT_DPOP_RSA_KEY.computeThumbprint().toString());
        String rsaDpop = signDpopProof(
                CLIENT_DPOP_RSA_KEY, JWSAlgorithm.RS256, "dpop+jwt", false,
                UUID.randomUUID().toString(), "GET", "http://localhost/api/v1/bnpl/limits/" + limitId,
                FIXED_NOW, rsaToken);
        mockMvc.perform(get("/api/v1/bnpl/limits/{limitId}", limitId)
                        .header("Authorization", "DPoP " + rsaToken)
                        .header("DPoP", rsaDpop)
                        .header("X-FAPI-Interaction-ID", INTERACTION_ID)
                        .header("traceparent", TRACEPARENT))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.limitId").value(limitId));

        mockMvc.perform(post("/api/v1/bnpl/purchases")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Authorization", "DPoP " + fullToken)
                        .header("DPoP", signedDpopProof("POST", "http://localhost/api/v1/bnpl/purchases", fullToken))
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
                        .header("DPoP", signedDpopProof("POST", "http://localhost/api/v1/bnpl/collections/run", fullToken))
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

        // List & query purchases, update funding source, and exercise 404/409 ProblemDetails
        MvcResult listRes = mockMvc.perform(get("/api/v1/bnpl/purchases?customerRef=CUST-H1")
                        .header("Authorization", "DPoP " + fullToken)
                        .header("DPoP", signedDpopProof("GET", "http://localhost/api/v1/bnpl/purchases", fullToken))
                        .header("X-FAPI-Interaction-ID", INTERACTION_ID)
                        .header("traceparent", TRACEPARENT))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].limitId").value(limitId))
                .andReturn();
        String purchaseId = MAPPER.readTree(listRes.getResponse().getContentAsString()).path("items").get(0).path("purchaseId").asText();

        mockMvc.perform(get("/api/v1/bnpl/purchases/{purchaseId}", purchaseId)
                        .header("Authorization", "DPoP " + fullToken)
                        .header("DPoP", signedDpopProof("GET", "http://localhost/api/v1/bnpl/purchases/" + purchaseId, fullToken))
                        .header("X-FAPI-Interaction-ID", INTERACTION_ID)
                        .header("traceparent", TRACEPARENT))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.purchaseId").value(purchaseId));

        mockMvc.perform(patch("/api/v1/bnpl/purchases/{purchaseId}/funding-source", purchaseId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Authorization", "DPoP " + fullToken)
                        .header("DPoP", signedDpopProof("PATCH", "http://localhost/api/v1/bnpl/purchases/" + purchaseId + "/funding-source", fullToken))
                        .header("X-FAPI-Interaction-ID", INTERACTION_ID)
                        .header("traceparent", TRACEPARENT)
                        .header("Idempotency-Key", "idem-http-bnpl-upd1")
                        .header("X-Agent-Mandate-ID", "MND-HTTP-BNPL")
                        .content("""
                                {"fundingRail":"SAVED_CARD","fundingRef":"card-http-updated"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.fundingRef").value("card-http-updated"));

        mockMvc.perform(post("/api/v1/bnpl/purchases/{purchaseId}/dunning/retry", purchaseId)
                        .header("Authorization", "DPoP " + fullToken)
                        .header("DPoP", signedDpopProof("POST", "http://localhost/api/v1/bnpl/purchases/" + purchaseId + "/dunning/retry", fullToken))
                        .header("X-FAPI-Interaction-ID", INTERACTION_ID)
                        .header("traceparent", TRACEPARENT)
                        .header("Idempotency-Key", "idem-http-bnpl-ret409")
                        .header("X-Agent-Mandate-ID", "MND-HTTP-BNPL"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("DUNNING_RETRY_NOT_APPLICABLE"));

        mockMvc.perform(get("/api/v1/bnpl/purchases/PUR-UNKNOWN")
                        .header("Authorization", "DPoP " + fullToken)
                        .header("DPoP", signedDpopProof("GET", "http://localhost/api/v1/bnpl/purchases/PUR-UNKNOWN", fullToken))
                        .header("X-FAPI-Interaction-ID", INTERACTION_ID)
                        .header("traceparent", TRACEPARENT))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("BNPL_PURCHASE_NOT_FOUND"));
    }

    @Test
    void rejectsUnsignedForgedExpiredUnboundAndReplayedTokensWith401() throws Exception {
        String validReadToken = signedAccessToken("lend.bnpl.read");
        String targetUrl = "http://localhost/api/v1/bnpl/limits/BNPL-X";

        // 1. Missing Authorization -> 401 UNAUTHORIZED
        mockMvc.perform(get("/api/v1/bnpl/limits/BNPL-X")
                        .header("DPoP", signedDpopProof("GET", targetUrl, validReadToken))
                        .header("X-FAPI-Interaction-ID", INTERACTION_ID)
                        .header("traceparent", TRACEPARENT))
                .andExpect(status().isUnauthorized())
                .andExpect(content().contentType(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));

        // 2. Unsigned alg=none JWT -> 401
        String unsignedJwt = new PlainJWT(new JWTClaimsSet.Builder()
                .issuer(ISSUER)
                .audience(AUDIENCE)
                .subject("agent-none")
                .claim("scope", "lend.bnpl.read")
                .claim("cnf", Map.of("jkt", CLIENT_DPOP_EC_KEY.computeThumbprint().toString()))
                .issueTime(Date.from(FIXED_NOW))
                .expirationTime(Date.from(FIXED_NOW.plusSeconds(300)))
                .build()).serialize();
        mockMvc.perform(get("/api/v1/bnpl/limits/BNPL-X")
                        .header("Authorization", "DPoP " + unsignedJwt)
                        .header("DPoP", signedDpopProof("GET", targetUrl, unsignedJwt))
                        .header("X-FAPI-Interaction-ID", INTERACTION_ID)
                        .header("traceparent", TRACEPARENT))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));

        // 3. Forged JWT signed by untrusted key -> 401
        String forgedJwt = signJwt(
                UNTRUSTED_EC_KEY, JWSAlgorithm.ES256, JOSEObjectType.JWT,
                ISSUER, AUDIENCE, "agent-forged", "lend.bnpl.read",
                FIXED_NOW, FIXED_NOW.plusSeconds(300), FIXED_NOW,
                CLIENT_DPOP_EC_KEY.computeThumbprint().toString());
        mockMvc.perform(get("/api/v1/bnpl/limits/BNPL-X")
                        .header("Authorization", "DPoP " + forgedJwt)
                        .header("DPoP", signedDpopProof("GET", targetUrl, forgedJwt))
                        .header("X-FAPI-Interaction-ID", INTERACTION_ID)
                        .header("traceparent", TRACEPARENT))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));

        // 4. Symmetric HS256 JWT rejected -> 401
        SignedJWT hs256Jwt = new SignedJWT(
                new JWSHeader(JWSAlgorithm.HS256),
                new JWTClaimsSet.Builder()
                        .issuer(ISSUER)
                        .audience(AUDIENCE)
                        .subject("agent-hs")
                        .claim("scope", "lend.bnpl.read")
                        .claim("cnf", Map.of("jkt", CLIENT_DPOP_EC_KEY.computeThumbprint().toString()))
                        .issueTime(Date.from(FIXED_NOW))
                        .expirationTime(Date.from(FIXED_NOW.plusSeconds(300)))
                        .build());
        hs256Jwt.sign(new MACSigner("0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.UTF_8)));
        String hsToken = hs256Jwt.serialize();
        mockMvc.perform(get("/api/v1/bnpl/limits/BNPL-X")
                        .header("Authorization", "DPoP " + hsToken)
                        .header("DPoP", signedDpopProof("GET", targetUrl, hsToken))
                        .header("X-FAPI-Interaction-ID", INTERACTION_ID)
                        .header("traceparent", TRACEPARENT))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));

        // 5. Expired access token -> 401
        String expiredJwt = signJwt(
                ISSUER_EC_KEY, JWSAlgorithm.ES256, JOSEObjectType.JWT,
                ISSUER, AUDIENCE, "agent-exp", "lend.bnpl.read",
                FIXED_NOW.minusSeconds(600), FIXED_NOW.minusSeconds(120), FIXED_NOW.minusSeconds(600),
                CLIENT_DPOP_EC_KEY.computeThumbprint().toString());
        mockMvc.perform(get("/api/v1/bnpl/limits/BNPL-X")
                        .header("Authorization", "DPoP " + expiredJwt)
                        .header("DPoP", signedDpopProof("GET", targetUrl, expiredJwt))
                        .header("X-FAPI-Interaction-ID", INTERACTION_ID)
                        .header("traceparent", TRACEPARENT))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));

        // 6. Future nbf -> 401
        String futureNbfJwt = signJwt(
                ISSUER_EC_KEY, JWSAlgorithm.ES256, JOSEObjectType.JWT,
                ISSUER, AUDIENCE, "agent-nbf", "lend.bnpl.read",
                FIXED_NOW, FIXED_NOW.plusSeconds(600), FIXED_NOW.plusSeconds(180),
                CLIENT_DPOP_EC_KEY.computeThumbprint().toString());
        mockMvc.perform(get("/api/v1/bnpl/limits/BNPL-X")
                        .header("Authorization", "DPoP " + futureNbfJwt)
                        .header("DPoP", signedDpopProof("GET", targetUrl, futureNbfJwt))
                        .header("X-FAPI-Interaction-ID", INTERACTION_ID)
                        .header("traceparent", TRACEPARENT))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));

        // 7. Wrong issuer or audience -> 401
        String wrongIssuerJwt = signJwt(
                ISSUER_EC_KEY, JWSAlgorithm.ES256, JOSEObjectType.JWT,
                "https://evil.example", AUDIENCE, "agent-iss", "lend.bnpl.read",
                FIXED_NOW, FIXED_NOW.plusSeconds(300), FIXED_NOW,
                CLIENT_DPOP_EC_KEY.computeThumbprint().toString());
        mockMvc.perform(get("/api/v1/bnpl/limits/BNPL-X")
                        .header("Authorization", "DPoP " + wrongIssuerJwt)
                        .header("DPoP", signedDpopProof("GET", targetUrl, wrongIssuerJwt))
                        .header("X-FAPI-Interaction-ID", INTERACTION_ID)
                        .header("traceparent", TRACEPARENT))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));

        String wrongAudJwt = signJwt(
                ISSUER_EC_KEY, JWSAlgorithm.ES256, JOSEObjectType.JWT,
                ISSUER, "https://other.service.internal", "agent-aud", "lend.bnpl.read",
                FIXED_NOW, FIXED_NOW.plusSeconds(300), FIXED_NOW,
                CLIENT_DPOP_EC_KEY.computeThumbprint().toString());
        mockMvc.perform(get("/api/v1/bnpl/limits/BNPL-X")
                        .header("Authorization", "DPoP " + wrongAudJwt)
                        .header("DPoP", signedDpopProof("GET", targetUrl, wrongAudJwt))
                        .header("X-FAPI-Interaction-ID", INTERACTION_ID)
                        .header("traceparent", TRACEPARENT))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));

        // 8. Missing DPoP header -> 401 INVALID_DPOP_PROOF
        mockMvc.perform(get("/api/v1/bnpl/limits/BNPL-X")
                        .header("Authorization", "DPoP " + validReadToken)
                        .header("X-FAPI-Interaction-ID", INTERACTION_ID)
                        .header("traceparent", TRACEPARENT))
                .andExpect(status().isUnauthorized())
                .andExpect(content().contentType(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("INVALID_DPOP_PROOF"));

        // 9. Wrong cnf.jkt (DPoP proof signed by different key) -> 401 INVALID_DPOP_PROOF
        String wrongKeyDpop = signDpopProof(
                UNTRUSTED_EC_KEY, JWSAlgorithm.ES256, "dpop+jwt", false,
                UUID.randomUUID().toString(), "GET", targetUrl, FIXED_NOW, validReadToken);
        mockMvc.perform(get("/api/v1/bnpl/limits/BNPL-X")
                        .header("Authorization", "DPoP " + validReadToken)
                        .header("DPoP", wrongKeyDpop)
                        .header("X-FAPI-Interaction-ID", INTERACTION_ID)
                        .header("traceparent", TRACEPARENT))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("INVALID_DPOP_PROOF"));

        // 10. DPoP proof embedding private key material -> 401 INVALID_DPOP_PROOF
        String privJwkDpop = signDpopProof(
                CLIENT_DPOP_EC_KEY, JWSAlgorithm.ES256, "dpop+jwt", true,
                UUID.randomUUID().toString(), "GET", targetUrl, FIXED_NOW, validReadToken);
        mockMvc.perform(get("/api/v1/bnpl/limits/BNPL-X")
                        .header("Authorization", "DPoP " + validReadToken)
                        .header("DPoP", privJwkDpop)
                        .header("X-FAPI-Interaction-ID", INTERACTION_ID)
                        .header("traceparent", TRACEPARENT))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("INVALID_DPOP_PROOF"));

        // 11. Mismatched htm -> 401 INVALID_DPOP_PROOF
        mockMvc.perform(get("/api/v1/bnpl/limits/BNPL-X")
                        .header("Authorization", "DPoP " + validReadToken)
                        .header("DPoP", signedDpopProof("POST", targetUrl, validReadToken))
                        .header("X-FAPI-Interaction-ID", INTERACTION_ID)
                        .header("traceparent", TRACEPARENT))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("INVALID_DPOP_PROOF"));

        // 12. Mismatched htu -> 401 INVALID_DPOP_PROOF
        mockMvc.perform(get("/api/v1/bnpl/limits/BNPL-X")
                        .header("Authorization", "DPoP " + validReadToken)
                        .header("DPoP", signedDpopProof("GET", "http://localhost/api/v1/bnpl/purchases", validReadToken))
                        .header("X-FAPI-Interaction-ID", INTERACTION_ID)
                        .header("traceparent", TRACEPARENT))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("INVALID_DPOP_PROOF"));

        // 13. Mismatched ath -> 401 INVALID_DPOP_PROOF
        String otherToken = signedAccessToken("lend.bnpl.read lend.bnpl.write");
        mockMvc.perform(get("/api/v1/bnpl/limits/BNPL-X")
                        .header("Authorization", "DPoP " + validReadToken)
                        .header("DPoP", signedDpopProof("GET", targetUrl, otherToken))
                        .header("X-FAPI-Interaction-ID", INTERACTION_ID)
                        .header("traceparent", TRACEPARENT))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("INVALID_DPOP_PROOF"));

        // 14. Stale DPoP iat -> 401 INVALID_DPOP_PROOF
        String staleDpop = signDpopProof(
                CLIENT_DPOP_EC_KEY, JWSAlgorithm.ES256, "dpop+jwt", false,
                UUID.randomUUID().toString(), "GET", targetUrl, FIXED_NOW.minusSeconds(600), validReadToken);
        mockMvc.perform(get("/api/v1/bnpl/limits/BNPL-X")
                        .header("Authorization", "DPoP " + validReadToken)
                        .header("DPoP", staleDpop)
                        .header("X-FAPI-Interaction-ID", INTERACTION_ID)
                        .header("traceparent", TRACEPARENT))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("INVALID_DPOP_PROOF"));

        // 15. Replayed DPoP jti -> second attempt fails with 401 INVALID_DPOP_PROOF
        String replayedDpop = signedDpopProof("GET", targetUrl, validReadToken);
        mockMvc.perform(get("/api/v1/bnpl/limits/BNPL-X")
                        .header("Authorization", "DPoP " + validReadToken)
                        .header("DPoP", replayedDpop)
                        .header("X-FAPI-Interaction-ID", INTERACTION_ID)
                        .header("traceparent", TRACEPARENT))
                .andExpect(status().isNotFound());
        mockMvc.perform(get("/api/v1/bnpl/limits/BNPL-X")
                        .header("Authorization", "DPoP " + validReadToken)
                        .header("DPoP", replayedDpop)
                        .header("X-FAPI-Interaction-ID", INTERACTION_ID)
                        .header("traceparent", TRACEPARENT))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("INVALID_DPOP_PROOF"));

        // 16. Fail-closed when verification JWKSource is null
        Fapi2DpopAuthenticationFilter nullKeyFilter = new Fapi2DpopAuthenticationFilter(
                MAPPER, null, ISSUER, AUDIENCE, FIXED_CLOCK);
        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/v1/bnpl/limits/BNPL-X");
        req.setScheme("http");
        req.setServerName("localhost");
        req.setServerPort(80);
        req.addHeader("Authorization", "DPoP " + validReadToken);
        req.addHeader("DPoP", signedDpopProof("GET", targetUrl, validReadToken));
        req.addHeader("X-FAPI-Interaction-ID", INTERACTION_ID);
        req.addHeader("traceparent", TRACEPARENT);
        MockHttpServletResponse res = new MockHttpServletResponse();
        nullKeyFilter.doFilter(req, res, new MockFilterChain());
        assertThat(res.getStatus()).isEqualTo(401);
    }

    @Test
    void enforcesRbac403Validation400Traceparent400AndProblemDetails() throws Exception {
        String readToken = signedAccessToken("lend.bnpl.read");

        // 1. Insufficient scope -> 403 FORBIDDEN via @PreAuthorize
        mockMvc.perform(post("/api/v1/bnpl/limits")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Authorization", "DPoP " + readToken)
                        .header("DPoP", signedDpopProof("POST", "http://localhost/api/v1/bnpl/limits", readToken))
                        .header("X-FAPI-Interaction-ID", INTERACTION_ID)
                        .header("traceparent", TRACEPARENT)
                        .header("Idempotency-Key", "idem-http-rbac-4031")
                        .content("""
                                {"customerRef":"C12","merchantId":"M12","approvedLimitMinorUnits":10000,"currency":"TRY","maxInstalments":6,"consentGranted":true}
                                """))
                .andExpect(status().isForbidden())
                .andExpect(content().contentType(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("FORBIDDEN"));

        // 2. Invalid X-FAPI-Interaction-ID -> 400 INVALID_REQUEST
        mockMvc.perform(get("/api/v1/bnpl/limits/BNPL-X")
                        .header("Authorization", "DPoP " + readToken)
                        .header("DPoP", signedDpopProof("GET", "http://localhost/api/v1/bnpl/limits/BNPL-X", readToken))
                        .header("X-FAPI-Interaction-ID", "not-a-uuid")
                        .header("traceparent", TRACEPARENT))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentType(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));

        // 3. All-zero W3C traceparent rejected -> 400 INVALID_REQUEST
        mockMvc.perform(get("/api/v1/bnpl/limits/BNPL-X")
                        .header("Authorization", "DPoP " + readToken)
                        .header("DPoP", signedDpopProof("GET", "http://localhost/api/v1/bnpl/limits/BNPL-X", readToken))
                        .header("X-FAPI-Interaction-ID", INTERACTION_ID)
                        .header("traceparent", "00-00000000000000000000000000000000-00f067aa0ba902b7-01"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));

        mockMvc.perform(get("/api/v1/bnpl/limits/BNPL-X")
                        .header("Authorization", "DPoP " + readToken)
                        .header("DPoP", signedDpopProof("GET", "http://localhost/api/v1/bnpl/limits/BNPL-X", readToken))
                        .header("X-FAPI-Interaction-ID", INTERACTION_ID)
                        .header("traceparent", "00-4bf92f3577b34da6a3ce929d0e0e4736-0000000000000000-01"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));

        // 4. Jakarta Bean Validation enforces OpenAPI bounds -> 400 INVALID_REQUEST
        String writeToken = signedAccessToken("lend.bnpl.write lend.bnpl.read");
        mockMvc.perform(post("/api/v1/bnpl/limits")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Authorization", "DPoP " + writeToken)
                        .header("DPoP", signedDpopProof("POST", "http://localhost/api/v1/bnpl/limits", writeToken))
                        .header("X-FAPI-Interaction-ID", INTERACTION_ID)
                        .header("traceparent", TRACEPARENT)
                        .header("Idempotency-Key", "idem-http-val-4001")
                        .content("""
                                {"customerRef":"C1","merchantId":"M1","approvedLimitMinorUnits":100,"currency":"usd","maxInstalments":6,"consentGranted":true}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));

        // 5. Revoked mandate -> 403 MANDATE_VIOLATION
        mandatePolicy.revoke("MND-REVOKED-HTTP");
        mockMvc.perform(post("/api/v1/bnpl/limits")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Authorization", "DPoP " + writeToken)
                        .header("DPoP", signedDpopProof("POST", "http://localhost/api/v1/bnpl/limits", writeToken))
                        .header("X-FAPI-Interaction-ID", INTERACTION_ID)
                        .header("traceparent", TRACEPARENT)
                        .header("Idempotency-Key", "idem-http-mnd-4031")
                        .header("X-Agent-Mandate-ID", "MND-REVOKED-HTTP")
                        .content("""
                                {"customerRef":"CUST-1","merchantId":"MERCH-1","approvedLimitMinorUnits":10000,"currency":"TRY","maxInstalments":6,"consentGranted":true}
                                """))
                .andExpect(status().isForbidden())
                .andExpect(content().contentType(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("MANDATE_VIOLATION"));

        // 6. Unknown limit -> 404 BNPL_LIMIT_NOT_FOUND
        mockMvc.perform(get("/api/v1/bnpl/limits/BNPL-MISSING-404")
                        .header("Authorization", "DPoP " + readToken)
                        .header("DPoP", signedDpopProof("GET", "http://localhost/api/v1/bnpl/limits/BNPL-MISSING-404", readToken))
                        .header("X-FAPI-Interaction-ID", INTERACTION_ID)
                        .header("traceparent", TRACEPARENT))
                .andExpect(status().isNotFound())
                .andExpect(content().contentType(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("BNPL_LIMIT_NOT_FOUND"));

        // 7. Excessive instalments > 12 -> 422 BNPL_RULE_VIOLATION
        MvcResult limRes = mockMvc.perform(post("/api/v1/bnpl/limits")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Authorization", "DPoP " + writeToken)
                        .header("DPoP", signedDpopProof("POST", "http://localhost/api/v1/bnpl/limits", writeToken))
                        .header("X-FAPI-Interaction-ID", INTERACTION_ID)
                        .header("traceparent", TRACEPARENT)
                        .header("Idempotency-Key", "idem-http-val-4221")
                        .content("""
                                {"customerRef":"CUST-422","merchantId":"MERCH-422","approvedLimitMinorUnits":600000,"currency":"TRY","maxInstalments":12,"consentGranted":true}
                                """))
                .andExpect(status().isCreated())
                .andReturn();
        String limId = MAPPER.readTree(limRes.getResponse().getContentAsString()).get("limitId").asText();
        mockMvc.perform(post("/api/v1/bnpl/purchases")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Authorization", "DPoP " + writeToken)
                        .header("DPoP", signedDpopProof("POST", "http://localhost/api/v1/bnpl/purchases", writeToken))
                        .header("X-FAPI-Interaction-ID", INTERACTION_ID)
                        .header("traceparent", TRACEPARENT)
                        .header("Idempotency-Key", "idem-http-pur-4221")
                        .content("""
                                {"limitId":"%s","orderId":"ORD-13","amountMinorUnits":120000,"currency":"TRY","instalmentsCount":13,"fundingRail":"SAVED_CARD","fundingRef":"card-1","purchaseDate":"2026-12-05"}
                                """.formatted(limId)))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(content().contentType(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("BNPL_RULE_VIOLATION"));
    }

    private static String signedAccessToken(String scope) throws Exception {
        return signJwt(
                ISSUER_EC_KEY,
                JWSAlgorithm.ES256,
                new JOSEObjectType("at+jwt"),
                ISSUER,
                AUDIENCE,
                "agent-ln-j3",
                scope,
                FIXED_NOW,
                FIXED_NOW.plusSeconds(300),
                FIXED_NOW,
                CLIENT_DPOP_EC_KEY.computeThumbprint().toString());
    }

    private static String signedDpopProof(String htm, String htu, String accessToken) throws Exception {
        return signDpopProof(
                CLIENT_DPOP_EC_KEY,
                JWSAlgorithm.ES256,
                "dpop+jwt",
                false,
                UUID.randomUUID().toString(),
                htm,
                htu,
                FIXED_NOW,
                accessToken);
    }

    private static String signJwt(
            JWK signingKey,
            JWSAlgorithm alg,
            JOSEObjectType typ,
            String issuer,
            String audience,
            String subject,
            String scope,
            Instant iat,
            Instant exp,
            Instant nbf,
            String cnfJkt) throws Exception {
        JWSHeader.Builder headerBuilder = new JWSHeader.Builder(alg)
                .keyID(signingKey.getKeyID());
        if (typ != null) {
            headerBuilder.type(typ);
        }
        JWTClaimsSet claims = new JWTClaimsSet.Builder()
                .issuer(issuer)
                .audience(audience)
                .subject(subject)
                .claim("scope", scope)
                .claim("cnf", Map.of("jkt", cnfJkt))
                .issueTime(Date.from(iat))
                .expirationTime(Date.from(exp))
                .notBeforeTime(Date.from(nbf))
                .build();
        SignedJWT jwt = new SignedJWT(headerBuilder.build(), claims);
        jwt.sign(signerFor(signingKey));
        return jwt.serialize();
    }

    private static String signDpopProof(
            JWK dpopKey,
            JWSAlgorithm alg,
            String typ,
            boolean embedPrivateKey,
            String jti,
            String htm,
            String htu,
            Instant iat,
            String accessToken) throws Exception {
        byte[] hash = MessageDigest.getInstance("SHA-256")
                .digest(accessToken.getBytes(StandardCharsets.US_ASCII));
        String ath = Base64.getUrlEncoder().withoutPadding().encodeToString(hash);
        JWTClaimsSet claims = new JWTClaimsSet.Builder()
                .jwtID(jti)
                .claim("htm", htm)
                .claim("htu", htu)
                .issueTime(Date.from(iat))
                .claim("ath", ath)
                .build();
        if (embedPrivateKey) {
            String headerJson = MAPPER.writeValueAsString(Map.of(
                    "alg", alg.getName(),
                    "typ", typ,
                    "jwk", dpopKey.toJSONObject()));
            String encodedHeader = Base64.getUrlEncoder().withoutPadding()
                    .encodeToString(headerJson.getBytes(StandardCharsets.UTF_8));
            String encodedPayload = Base64.getUrlEncoder().withoutPadding()
                    .encodeToString(claims.toString().getBytes(StandardCharsets.UTF_8));
            String signingInput = encodedHeader + "." + encodedPayload;
            String signature = signerFor(dpopKey)
                    .sign(new JWSHeader.Builder(alg).build(), signingInput.getBytes(StandardCharsets.US_ASCII))
                    .toString();
            return signingInput + "." + signature;
        }
        JWSHeader header = new JWSHeader.Builder(alg)
                .type(new JOSEObjectType(typ))
                .jwk(dpopKey.toPublicJWK())
                .build();
        SignedJWT jwt = new SignedJWT(header, claims);
        jwt.sign(signerFor(dpopKey));
        return jwt.serialize();
    }

    private static JWSSigner signerFor(JWK key) throws Exception {
        if (key instanceof ECKey ecKey) {
            return new ECDSASigner(ecKey.toECPrivateKey());
        }
        if (key instanceof RSAKey rsaKey) {
            return new RSASSASigner(rsaKey.toRSAPrivateKey());
        }
        throw new IllegalArgumentException("Unsupported JWK: " + key.getKeyType());
    }

    private static ECKey generateEcKey(String keyId) {
        try {
            KeyPairGenerator gen = KeyPairGenerator.getInstance("EC");
            gen.initialize(new ECGenParameterSpec("secp256r1"));
            KeyPair kp = gen.generateKeyPair();
            return new ECKey.Builder(Curve.P_256, (ECPublicKey) kp.getPublic())
                    .privateKey((ECPrivateKey) kp.getPrivate())
                    .keyID(keyId)
                    .build();
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to generate EC P-256 test key", ex);
        }
    }

    private static RSAKey generateRsaKey(String keyId) {
        try {
            KeyPairGenerator gen = KeyPairGenerator.getInstance("RSA");
            gen.initialize(2048);
            KeyPair kp = gen.generateKeyPair();
            return new RSAKey.Builder((RSAPublicKey) kp.getPublic())
                    .privateKey((RSAPrivateKey) kp.getPrivate())
                    .keyID(keyId)
                    .build();
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to generate RSA test key", ex);
        }
    }
}
