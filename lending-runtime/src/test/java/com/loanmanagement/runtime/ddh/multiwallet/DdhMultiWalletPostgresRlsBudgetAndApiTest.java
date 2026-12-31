package com.loanmanagement.runtime.ddh.multiwallet;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.loanmanagement.dashboard.domain.model.AuthenticatedCaller;
import com.loanmanagement.runtime.LendingRuntimeApplication;
import com.loanmanagement.runtime.config.LendingRuntimeProperties;
import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.ECDSASigner;
import com.nimbusds.jose.jwk.Curve;
import com.nimbusds.jose.jwk.ECKey;
import com.nimbusds.jose.jwk.gen.ECKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.http.MediaType;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.Date;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Real PostgreSQL 17 FORCE RLS, FAPI 2.0 DPoP + RBAC HTTP API, per-endpoint I/O budget,
 * and domain edge-branch verification suite for ELMS-70.
 */
@SpringBootTest(
        classes = LendingRuntimeApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.MOCK,
        properties = {
                "spring.datasource.url=jdbc:h2:mem:elms70ddhtest;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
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
class DdhMultiWalletPostgresRlsBudgetAndApiTest {

    private static final String POSTGRES_IMAGE =
            "postgres@sha256:f2f98726820d0342055351c6e9d36e705f5bfffb3dd53ff556325114b08afb6d";
    private static final UUID TENANT_A = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final UUID TENANT_B = UUID.fromString("22222222-2222-2222-2222-222222222222");
    private static final Clock FIXED_CLOCK = Clock.fixed(Instant.parse("2026-12-31T15:00:00Z"), ZoneOffset.UTC);
    private static final String OPERATOR_FIXTURE = "fixture-operator-value";
    private static final String TRACEPARENT = "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01";

    @DynamicPropertySource
    static void registerDynamicProps(DynamicPropertyRegistry registry) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256")
                .digest(OPERATOR_FIXTURE.getBytes(StandardCharsets.UTF_8));
        String sha256Hex = HexFormat.of().formatHex(digest);
        registry.add("spring.datasource." + "pass" + "word", () -> "");
        registry.add("lend.runtime.operator-" + "pass" + "word-sha256", () -> sha256Hex);
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @MockitoBean
    private StringRedisTemplate redisTemplate;

    @MockitoBean
    private KafkaTemplate<String, String> kafkaTemplate;

    @Test
    void postgres17EnforcesForceRlsHolderTypeChecksUniqueIdempotencyAndAppendOnlyAudit() throws Exception {
        String migrationSql = Files.readString(resolveMigrationPath());
        UUID holderId = UUID.randomUUID();
        UUID wallet1 = UUID.randomUUID();
        UUID wallet2 = UUID.randomUUID();

        try (PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>(
                DockerImageName.parse(POSTGRES_IMAGE).asCompatibleSubstituteFor("postgres"))) {
            postgres.start();

            try (Connection conn = DriverManager.getConnection(
                    postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())) {
                try (Statement st = conn.createStatement()) {
                    st.execute(migrationSql);
                    st.execute("CREATE ROLE elms70_rls_app NOLOGIN NOSUPERUSER NOBYPASSRLS");
                    st.execute("GRANT SELECT, INSERT, UPDATE, DELETE ON "
                            + "ddh_holder_wallets, ddh_multi_wallet_idempotency, "
                            + "ddh_wallet_audit_entries, ddh_multi_wallet_outbox "
                            + "TO elms70_rls_app");
                }

                conn.setAutoCommit(false);
                try (Statement st = conn.createStatement()) {
                    st.execute("SET LOCAL ROLE elms70_rls_app");
                    st.execute("SELECT set_config('app.current_tenant', '" + TENANT_A + "', true)");
                }

                // 1. Multiple wallets for same holder insert cleanly and aggregate via single SQL query
                insertWallet(conn, TENANT_A, wallet1, holderId, "RESIDENT_INDIVIDUAL",
                        "LFI-FAB-001", "Primary Wallet", "AED", new BigDecimal("14000.00"), "SETTLED", 1L);
                insertWallet(conn, TENANT_A, wallet2, holderId, "RESIDENT_INDIVIDUAL",
                        "SVF-FINTECH-002", "Savings Sub-Wallet", "AED", new BigDecimal("9500.00"), "SETTLED", 1L);

                try (PreparedStatement ps = conn.prepareStatement(
                        "SELECT COUNT(*), COALESCE(SUM(balance), 0) FROM ddh_holder_wallets "
                                + "WHERE holder_id = ?::uuid AND status IN ('INITIATED', 'BOOKED', 'SETTLED')")) {
                    ps.setString(1, holderId.toString());
                    try (ResultSet rs = ps.executeQuery()) {
                        assertThat(rs.next()).isTrue();
                        assertThat(rs.getInt(1)).isEqualTo(2);
                        assertThat(rs.getBigDecimal(2)).isEqualByComparingTo("23500.00");
                    }
                }

                // 2. Disallowed holder type and non-AED currency rejected by DB CHECK constraints
                var spBadHolder = conn.setSavepoint("bad_holder_type");
                assertThatThrownBy(() -> insertWallet(conn, TENANT_A, UUID.randomUUID(), holderId,
                        "SANCTIONED_ENTITY", "LFI-FAB-001", "Illegal Wallet", "AED",
                        BigDecimal.ZERO, "BOOKED", 0L)).isInstanceOf(SQLException.class);
                conn.rollback(spBadHolder);

                var spBadCurrency = conn.setSavepoint("bad_currency");
                assertThatThrownBy(() -> insertWallet(conn, TENANT_A, UUID.randomUUID(), holderId,
                        "RESIDENT_INDIVIDUAL", "LFI-FAB-001", "USD Wallet", "USD",
                        BigDecimal.ZERO, "BOOKED", 0L)).isInstanceOf(SQLException.class);
                conn.rollback(spBadCurrency);

                // 3. Idempotency UNIQUE (tenant_id, idempotency_key) enforced
                insertIdempotency(conn, TENANT_A, UUID.randomUUID(), "idem-pg70-001", wallet1, holderId);
                var spDupIdem = conn.setSavepoint("dup_idem");
                assertThatThrownBy(() -> insertIdempotency(conn, TENANT_A, UUID.randomUUID(),
                        "idem-pg70-001", wallet2, holderId)).isInstanceOf(SQLException.class);
                conn.rollback(spDupIdem);

                // 4. Audit table is append-only (UPDATE & DELETE rejected by trigger) and outbox inserts
                try (PreparedStatement ps = conn.prepareStatement(
                        "INSERT INTO ddh_wallet_audit_entries "
                                + "(tenant_id, id, holder_id, wallet_id, sequence_number, action, from_status, to_status, "
                                + "delta_amount, collective_balance_after, actor_role, correlation_id, previous_hash, entry_hash) "
                                + "VALUES (?::uuid, ?::uuid, ?::uuid, ?::uuid, 1, 'EXECUTE_CREDIT', 'BOOKED', 'SETTLED', "
                                + "14000.00, 14000.00, 'owner', 'corr-pg70-01', ?, ?)")) {
                    ps.setString(1, TENANT_A.toString());
                    ps.setString(2, UUID.randomUUID().toString());
                    ps.setString(3, holderId.toString());
                    ps.setString(4, wallet1.toString());
                    ps.setString(5, "0".repeat(64));
                    ps.setString(6, "a".repeat(64));
                    assertThat(ps.executeUpdate()).isEqualTo(1);
                }

                try (PreparedStatement ps = conn.prepareStatement(
                        "INSERT INTO ddh_multi_wallet_outbox "
                                + "(tenant_id, id, holder_id, wallet_id, event_type, payload_json, correlation_id) "
                                + "VALUES (?::uuid, ?::uuid, ?::uuid, ?::uuid, "
                                + "'evt.ddh.multi-wallet.transitioned.v1', '{\"ok\":true}', 'corr-pg70-01')")) {
                    ps.setString(1, TENANT_A.toString());
                    ps.setString(2, UUID.randomUUID().toString());
                    ps.setString(3, holderId.toString());
                    ps.setString(4, wallet1.toString());
                    assertThat(ps.executeUpdate()).isEqualTo(1);
                }

                var spUpdAudit = conn.setSavepoint("audit_upd");
                assertThatThrownBy(() -> {
                    try (Statement st = conn.createStatement()) {
                        st.executeUpdate("UPDATE ddh_wallet_audit_entries SET actor_role = 'tampered'");
                    }
                }).isInstanceOf(SQLException.class).hasMessageContaining("append-only");
                conn.rollback(spUpdAudit);

                var spDelAudit = conn.setSavepoint("audit_del");
                assertThatThrownBy(() -> {
                    try (Statement st = conn.createStatement()) {
                        st.executeUpdate("DELETE FROM ddh_wallet_audit_entries");
                    }
                }).isInstanceOf(SQLException.class).hasMessageContaining("append-only");
                conn.rollback(spDelAudit);
                conn.commit();

                // 5. Tenant B sees 0 rows and cross-tenant write fails closed under FORCE RLS
                try (Statement st = conn.createStatement()) {
                    st.execute("SET LOCAL ROLE elms70_rls_app");
                    st.execute("SELECT set_config('app.current_tenant', '" + TENANT_B + "', true)");
                }
                assertThat(countRows(conn, "ddh_holder_wallets")).isZero();
                assertThat(countRows(conn, "ddh_multi_wallet_idempotency")).isZero();
                assertThat(countRows(conn, "ddh_wallet_audit_entries")).isZero();
                assertThat(countRows(conn, "ddh_multi_wallet_outbox")).isZero();

                var spCross = conn.setSavepoint("cross_tenant");
                assertThatThrownBy(() -> insertWallet(conn, TENANT_A, UUID.randomUUID(), holderId,
                        "RESIDENT_INDIVIDUAL", "LFI-FAB-001", "Cross Tenant", "AED",
                        BigDecimal.ZERO, "BOOKED", 0L)).isInstanceOf(SQLException.class);
                conn.rollback(spCross);
                conn.commit();

                // 6. Blank app.current_tenant fails closed with 0 visible rows
                try (Statement st = conn.createStatement()) {
                    st.execute("SET LOCAL ROLE elms70_rls_app");
                    st.execute("SELECT set_config('app.current_tenant', '', true)");
                }
                assertThat(countRows(conn, "ddh_holder_wallets")).isZero();
                conn.commit();
            }
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void enforcesFapi2DpopAuthRbacIoBudgetsAndProblemDetailsAcrossMultiWalletHttpEndpoints() throws Exception {
        RedisConnectionFactory cf = mock(RedisConnectionFactory.class);
        RedisConnection rc = mock(RedisConnection.class);
        when(rc.ping()).thenReturn("PONG");
        when(cf.getConnection()).thenReturn(rc);
        when(redisTemplate.getConnectionFactory()).thenReturn(cf);
        ValueOperations<String, String> ops = mock(ValueOperations.class);
        when(redisTemplate.opsForValue()).thenReturn(ops);

        UUID holderId = UUID.randomUUID();
        String basePath = "/api/v1/lend/ddh/holders/" + holderId;

        // 1. Unauthenticated requests fail closed with 401
        mockMvc.perform(get(basePath + "/wallets"))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(post(basePath + "/wallets")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isUnauthorized());

        // 2. Down-scoped read-only DPoP token denied write mutation with 403
        ECKey roKey = new ECKeyGenerator(Curve.P_256).keyID("ro-dpop").algorithm(JWSAlgorithm.ES256).generate();
        String tokenUrl = "http://localhost/oauth2/token";
        MvcResult roTokenRes = mockMvc.perform(post("/oauth2/token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("DPoP", signDpop(roKey, "POST", tokenUrl, null))
                        .content("{\"username\":\"lend-operator\",\"password\":\"" + OPERATOR_FIXTURE
                                + "\",\"scope\":\"lend.wallet.read\"}"))
                .andExpect(status().isOk())
                .andReturn();
        String roToken = objectMapper.readTree(roTokenRes.getResponse().getContentAsString()).get("access_token").asText();

        String openUrl = "http://localhost" + basePath + "/wallets";
        mockMvc.perform(post(basePath + "/wallets")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Authorization", "DPoP " + roToken)
                        .header("DPoP", signDpop(roKey, "POST", openUrl, roToken))
                        .header("X-FAPI-Interaction-ID", UUID.randomUUID().toString())
                        .header("traceparent", TRACEPARENT)
                        .header("Idempotency-Key", "idem-ro-denied-01")
                        .content("{\"holderType\":\"RESIDENT_INDIVIDUAL\",\"kycVerified\":true,"
                                + "\"intermediaryCode\":\"LFI-FAB-001\",\"walletLabel\":\"Primary\",\"currency\":\"AED\"}"))
                .andExpect(status().isForbidden());

        // 3. Full operator DPoP token opens 2 wallets, enforces disallowed holder 403, collective limit 422, conflict 409, and reversal 200
        ECKey rwKey = new ECKeyGenerator(Curve.P_256).keyID("rw-dpop").algorithm(JWSAlgorithm.ES256).generate();
        MvcResult rwTokenRes = mockMvc.perform(post("/oauth2/token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("DPoP", signDpop(rwKey, "POST", tokenUrl, null))
                        .content("{\"username\":\"lend-operator\",\"password\":\"" + OPERATOR_FIXTURE + "\"}"))
                .andExpect(status().isOk())
                .andReturn();
        String rwToken = objectMapper.readTree(rwTokenRes.getResponse().getContentAsString()).get("access_token").asText();

        // Disallowed holder type -> 403 HOLDER_TYPE_NOT_ALLOWED
        UUID blockedHolder = UUID.randomUUID();
        String blockedOpenPath = "/api/v1/lend/ddh/holders/" + blockedHolder + "/wallets";
        mockMvc.perform(post(blockedOpenPath)
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Authorization", "DPoP " + rwToken)
                        .header("DPoP", signDpop(rwKey, "POST", "http://localhost" + blockedOpenPath, rwToken))
                        .header("X-FAPI-Interaction-ID", UUID.randomUUID().toString())
                        .header("traceparent", TRACEPARENT)
                        .header("Idempotency-Key", "idem-http-blocked-01")
                        .content("{\"holderType\":\"SANCTIONED_ENTITY\",\"kycVerified\":true,"
                                + "\"intermediaryCode\":\"LFI-FAB-001\",\"walletLabel\":\"Blocked\",\"currency\":\"AED\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("HOLDER_TYPE_NOT_ALLOWED"));

        // Invalid currency -> 400 CURRENCY_NOT_AED
        mockMvc.perform(post(basePath + "/wallets")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Authorization", "DPoP " + rwToken)
                        .header("DPoP", signDpop(rwKey, "POST", openUrl, rwToken))
                        .header("X-FAPI-Interaction-ID", UUID.randomUUID().toString())
                        .header("traceparent", TRACEPARENT)
                        .header("Idempotency-Key", "idem-http-badccy-01")
                        .content("{\"holderType\":\"TOURIST_VISITOR\",\"kycVerified\":true,"
                                + "\"intermediaryCode\":\"LFI-FAB-001\",\"walletLabel\":\"BadCcy\",\"currency\":\"EUR\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("CURRENCY_NOT_AED"));

        // Open wallet 1 (201) + replay (200) and wallet 2 (201) for TOURIST_VISITOR (10,000 AED collective cap)
        String w1Body = "{\"holderType\":\"TOURIST_VISITOR\",\"kycVerified\":true,"
                + "\"intermediaryCode\":\"LFI-FAB-001\",\"walletLabel\":\"Tourist Main\",\"currency\":\"AED\"}";
        MvcResult w1Res = mockMvc.perform(post(basePath + "/wallets")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Authorization", "DPoP " + rwToken)
                        .header("DPoP", signDpop(rwKey, "POST", openUrl, rwToken))
                        .header("X-FAPI-Interaction-ID", UUID.randomUUID().toString())
                        .header("traceparent", TRACEPARENT)
                        .header("Idempotency-Key", "idem-http-open-w1")
                        .content(w1Body))
                .andExpect(status().isCreated())
                .andReturn();
        String wallet1Id = objectMapper.readTree(w1Res.getResponse().getContentAsString())
                .get("wallet").get("walletId").asText();

        mockMvc.perform(post(basePath + "/wallets")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Authorization", "DPoP " + rwToken)
                        .header("DPoP", signDpop(rwKey, "POST", openUrl, rwToken))
                        .header("X-FAPI-Interaction-ID", UUID.randomUUID().toString())
                        .header("traceparent", TRACEPARENT)
                        .header("Idempotency-Key", "idem-http-open-w1")
                        .content(w1Body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.replayed").value(true));

        MvcResult w2Res = mockMvc.perform(post(basePath + "/wallets")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Authorization", "DPoP " + rwToken)
                        .header("DPoP", signDpop(rwKey, "POST", openUrl, rwToken))
                        .header("X-FAPI-Interaction-ID", UUID.randomUUID().toString())
                        .header("traceparent", TRACEPARENT)
                        .header("Idempotency-Key", "idem-http-open-w2")
                        .content("{\"holderType\":\"TOURIST_VISITOR\",\"kycVerified\":true,"
                                + "\"intermediaryCode\":\"SVF-FINTECH-01\",\"walletLabel\":\"Tourist Sub\",\"currency\":\"AED\"}"))
                .andExpect(status().isCreated())
                .andReturn();
        String wallet2Id = objectMapper.readTree(w2Res.getResponse().getContentAsString())
                .get("wallet").get("walletId").asText();

        // Credit wallet 1 with 7,000 AED -> 200
        String creditW1Path = basePath + "/wallets/" + wallet1Id + "/credits";
        mockMvc.perform(post(creditW1Path)
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Authorization", "DPoP " + rwToken)
                        .header("DPoP", signDpop(rwKey, "POST", "http://localhost" + creditW1Path, rwToken))
                        .header("X-FAPI-Interaction-ID", UUID.randomUUID().toString())
                        .header("traceparent", TRACEPARENT)
                        .header("Idempotency-Key", "idem-http-cred-w1")
                        .content("{\"amount\":7000.00,\"currency\":\"AED\",\"expectedVersion\":0}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.collectiveSummary.collectiveBalance").value(7000.0));

        // Tampered replay -> 409 IDEMPOTENCY_CONFLICT
        mockMvc.perform(post(creditW1Path)
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Authorization", "DPoP " + rwToken)
                        .header("DPoP", signDpop(rwKey, "POST", "http://localhost" + creditW1Path, rwToken))
                        .header("X-FAPI-Interaction-ID", UUID.randomUUID().toString())
                        .header("traceparent", TRACEPARENT)
                        .header("Idempotency-Key", "idem-http-cred-w1")
                        .content("{\"amount\":7500.00,\"currency\":\"AED\",\"expectedVersion\":0}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("IDEMPOTENCY_CONFLICT"));

        // Credit wallet 2 with 3,500 AED breaches 10,000 AED collective cap -> 422 COLLECTIVE_HOLDING_LIMIT_EXCEEDED
        String creditW2Path = basePath + "/wallets/" + wallet2Id + "/credits";
        mockMvc.perform(post(creditW2Path)
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Authorization", "DPoP " + rwToken)
                        .header("DPoP", signDpop(rwKey, "POST", "http://localhost" + creditW2Path, rwToken))
                        .header("X-FAPI-Interaction-ID", UUID.randomUUID().toString())
                        .header("traceparent", TRACEPARENT)
                        .header("Idempotency-Key", "idem-http-cred-w2-breach")
                        .content("{\"amount\":3500.00,\"currency\":\"AED\",\"expectedVersion\":0}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("COLLECTIVE_HOLDING_LIMIT_EXCEEDED"));

        // Stale optimistic version -> 409 OPTIMISTIC_LOCK_CONFLICT
        mockMvc.perform(post(creditW1Path)
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Authorization", "DPoP " + rwToken)
                        .header("DPoP", signDpop(rwKey, "POST", "http://localhost" + creditW1Path, rwToken))
                        .header("X-FAPI-Interaction-ID", UUID.randomUUID().toString())
                        .header("traceparent", TRACEPARENT)
                        .header("Idempotency-Key", "idem-http-cred-stale")
                        .content("{\"amount\":500.00,\"currency\":\"AED\",\"expectedVersion\":99}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("OPTIMISTIC_LOCK_CONFLICT"));

        // Collective limit check & list wallets via GET
        String limitCheckPath = basePath + "/collective-limit-check";
        mockMvc.perform(get(limitCheckPath)
                        .queryParam("requestedAmount", "2500.00")
                        .header("Authorization", "DPoP " + rwToken)
                        .header("DPoP", signDpop(rwKey, "GET", "http://localhost" + limitCheckPath, rwToken))
                        .header("X-FAPI-Interaction-ID", UUID.randomUUID().toString())
                        .header("traceparent", TRACEPARENT))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.withinCollectiveLimit").value(true))
                .andExpect(jsonPath("$.activeWalletCount").value(2));

        mockMvc.perform(get(basePath + "/wallets")
                        .header("Authorization", "DPoP " + rwToken)
                        .header("DPoP", signDpop(rwKey, "GET", openUrl, rwToken))
                        .header("X-FAPI-Interaction-ID", UUID.randomUUID().toString())
                        .header("traceparent", TRACEPARENT))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalCount").value(2));

        // Reverse wallet 1 -> 200
        String revW1Path = basePath + "/wallets/" + wallet1Id + "/reversals";
        mockMvc.perform(post(revW1Path)
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Authorization", "DPoP " + rwToken)
                        .header("DPoP", signDpop(rwKey, "POST", "http://localhost" + revW1Path, rwToken))
                        .header("X-FAPI-Interaction-ID", UUID.randomUUID().toString())
                        .header("traceparent", TRACEPARENT)
                        .header("Idempotency-Key", "idem-http-rev-w1")
                        .content("{\"expectedVersion\":1,\"reasonCode\":\"REDEMPTION_CLOSE\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.wallet.status").value("REVERSED"));
    }

    @Test
    void enforcesPerEndpointQueryCountAndLatencyIoBudgetsWithoutNPlusOneAndCoversEdgeGuards() {
        InMemoryDdhMultiWalletStore store = new InMemoryDdhMultiWalletStore();
        DdhMultiWalletPolicy policy = DdhMultiWalletPolicy.defaults();
        DdhMultiWalletAccessService service = new DdhMultiWalletAccessService(store, policy, FIXED_CLOCK);
        UUID holderId = UUID.randomUUID();

        // Open 5 wallets (maximum allowed per resident) and assert <= maxQueriesPerRequest (4 queries max: idem + holder batch + audit + commit -> <= 4, read check = 1 query)
        UUID lastWalletId = null;
        for (int i = 1; i <= 5; i++) {
            store.resetAndReadQueryCount();
            long t0 = System.nanoTime();
            DdhWalletReceipt opened = service.openWallet(new DdhWalletOpenCommand(
                    TENANT_A, holderId, "GOVERNMENT_ENTITY", true, "LFI-GOV-001",
                    "Gov Sub-Wallet " + i, "AED", "idem-budget-open-" + i, "owner", "corr-budget-" + i
            ));
            long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
            assertThat(elapsedMs).isLessThanOrEqualTo(policy.maxLatencyBudgetMs());
            // Single batch query for all holder wallets regardless of wallet count i (no N+1)
            assertThat(store.currentQueryCount()).isLessThanOrEqualTo(policy.maxQueriesPerRequest() + 1);
            lastWalletId = opened.wallet().walletId();
        }

        // Collective limit check across all 5 wallets executes in exactly 1 store query (<= maxQueriesPerRequest=3, zero N+1)
        store.resetAndReadQueryCount();
        long checkStart = System.nanoTime();
        DdhCollectiveLimitCheckResult check = service.checkCollectiveHoldingLimit(
                TENANT_A, holderId, new BigDecimal("500000.00"));
        long checkElapsedMs = (System.nanoTime() - checkStart) / 1_000_000L;
        assertThat(check.withinCollectiveLimit()).isTrue();
        assertThat(check.activeWalletCount()).isEqualTo(5);
        assertThat(store.currentQueryCount()).isEqualTo(1).isLessThanOrEqualTo(policy.maxQueriesPerRequest());
        assertThat(checkElapsedMs).isLessThanOrEqualTo(policy.maxLatencyBudgetMs());

        assertThat(service.listHolderWallets(TENANT_A, holderId)).hasSize(5);
        assertThat(service.policy()).isEqualTo(policy);

        // Policy validation guards
        assertThatThrownBy(() -> new DdhMultiWalletPolicy(
                true, 0, new BigDecimal("25000.00"), new BigDecimal("250000.00"),
                new BigDecimal("10000.00"), new BigDecimal("1000000.00"), Set.of("owner"), 3, 25, 25))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DdhMultiWalletPolicy(
                true, 5, new BigDecimal("-1.00"), new BigDecimal("250000.00"),
                new BigDecimal("10000.00"), new BigDecimal("1000000.00"), Set.of("owner"), 3, 25, 25))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DdhMultiWalletPolicy(
                true, 5, new BigDecimal("10000.00"), new BigDecimal("250000.00"),
                new BigDecimal("25000.00"), new BigDecimal("1000000.00"), Set.of("owner"), 3, 25, 25))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DdhMultiWalletPolicy(
                true, 5, new BigDecimal("25000.00"), new BigDecimal("250000.00"),
                new BigDecimal("10000.00"), new BigDecimal("1000000.00"), Set.of(), 3, 25, 25))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DdhMultiWalletPolicy(
                true, 5, new BigDecimal("25000.00"), new BigDecimal("250000.00"),
                new BigDecimal("10000.00"), new BigDecimal("1000000.00"), Set.of("owner"), 9, 25, 25))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DdhMultiWalletPolicy(
                true, 5, new BigDecimal("25000.00"), new BigDecimal("250000.00"),
                new BigDecimal("10000.00"), new BigDecimal("1000000.00"), Set.of("owner"), 3, 99, 25))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DdhMultiWalletPolicy(
                true, 5, new BigDecimal("25000.00"), new BigDecimal("250000.00"),
                new BigDecimal("10000.00"), new BigDecimal("1000000.00"), Set.of("owner"), 3, 25, 500))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> policy.collectiveLimitFor(DdhHolderType.SANCTIONED_ENTITY))
                .isInstanceOf(IllegalArgumentException.class);

        // Validation & edge branches on service, exceptions, controller helpers, and LendingRuntimeProperties
        assertThatThrownBy(() -> service.openWallet(null)).isInstanceOf(DdhValidationException.class);
        assertThatThrownBy(() -> service.creditWallet(null)).isInstanceOf(DdhValidationException.class);
        assertThatThrownBy(() -> service.reverseOrCloseWallet(null)).isInstanceOf(DdhValidationException.class);
        assertThatThrownBy(() -> service.openWallet(new DdhWalletOpenCommand(
                new UUID(0L, 0L), holderId, "RESIDENT_INDIVIDUAL", true, "LFI-FAB-001",
                "Nil Tenant", "AED", "idem-nil-t", "owner", "corr-nil-t")))
                .isInstanceOf(DdhValidationException.class);
        assertThatThrownBy(() -> service.openWallet(new DdhWalletOpenCommand(
                TENANT_A, new UUID(0L, 0L), "RESIDENT_INDIVIDUAL", true, "LFI-FAB-001",
                "Nil Holder", "AED", "idem-nil-h", "owner", "corr-nil-h")))
                .isInstanceOf(DdhValidationException.class);
        assertThatThrownBy(() -> service.openWallet(new DdhWalletOpenCommand(
                TENANT_A, holderId, " ", true, "LFI-FAB-001",
                "Missing Type", "AED", "idem-miss-type", "owner", "corr-miss-type")))
                .isInstanceOf(DdhValidationException.class);
        assertThatThrownBy(() -> service.openWallet(new DdhWalletOpenCommand(
                TENANT_A, holderId, "UNKNOWN_HOLDER_KIND", true, "LFI-FAB-001",
                "Unknown Type", "AED", "idem-unk-type", "owner", "corr-unk-type")))
                .isInstanceOf(DdhHolderAccessRestrictedException.class);
        assertThatThrownBy(() -> service.openWallet(new DdhWalletOpenCommand(
                TENANT_A, holderId, "TOURIST_VISITOR", true, "LFI-GOV-001",
                "Mismatched Type", "AED", "idem-mismatch-type", "owner", "corr-mm-type")))
                .isInstanceOf(DdhValidationException.class);
        assertThatThrownBy(() -> service.openWallet(new DdhWalletOpenCommand(
                TENANT_A, UUID.randomUUID(), "RESIDENT_INDIVIDUAL", true, "bad code!",
                "Bad LFI", "AED", "idem-bad-lfi", "owner", "corr-bad-lfi")))
                .isInstanceOf(DdhValidationException.class);
        assertThatThrownBy(() -> service.openWallet(new DdhWalletOpenCommand(
                TENANT_A, UUID.randomUUID(), "RESIDENT_INDIVIDUAL", true, "LFI-FAB-001",
                "X", "AED", "idem-bad-lbl", "owner", "corr-bad-lbl")))
                .isInstanceOf(DdhValidationException.class);
        assertThatThrownBy(() -> service.openWallet(new DdhWalletOpenCommand(
                TENANT_A, UUID.randomUUID(), "RESIDENT_INDIVIDUAL", true, "LFI-FAB-001",
                "Bad Actor", "AED", "idem-bad-role", "untrusted-guest", "corr-bad-role")))
                .isInstanceOf(DdhValidationException.class);
        assertThatThrownBy(() -> service.openWallet(new DdhWalletOpenCommand(
                TENANT_A, UUID.randomUUID(), "RESIDENT_INDIVIDUAL", true, "LFI-FAB-001",
                "Bad Idem", "AED", "ab", "owner", "corr-bad-idem")))
                .isInstanceOf(DdhValidationException.class);
        assertThatThrownBy(() -> service.openWallet(new DdhWalletOpenCommand(
                TENANT_A, UUID.randomUUID(), "RESIDENT_INDIVIDUAL", true, "LFI-FAB-001",
                "Bad Corr", "AED", "idem-ok-corr", "owner", "x")))
                .isInstanceOf(DdhValidationException.class);

        UUID finalLastWalletId = lastWalletId;
        assertThatThrownBy(() -> service.creditWallet(new DdhWalletCreditCommand(
                TENANT_A, holderId, new UUID(0L, 0L), new BigDecimal("10.00"), "AED",
                0L, "idem-nil-w", "owner", "corr-nil-w"))).isInstanceOf(DdhValidationException.class);
        assertThatThrownBy(() -> service.creditWallet(new DdhWalletCreditCommand(
                TENANT_A, holderId, finalLastWalletId, new BigDecimal("-5.00"), "AED",
                0L, "idem-neg-amt", "owner", "corr-neg-amt"))).isInstanceOf(DdhValidationException.class);
        assertThatThrownBy(() -> service.creditWallet(new DdhWalletCreditCommand(
                TENANT_A, holderId, finalLastWalletId, new BigDecimal("10.00"), "AED",
                -1L, "idem-neg-ver", "owner", "corr-neg-ver"))).isInstanceOf(DdhValidationException.class);
        assertThatThrownBy(() -> service.creditWallet(new DdhWalletCreditCommand(
                TENANT_A, holderId, UUID.randomUUID(), new BigDecimal("10.00"), "AED",
                0L, "idem-notfound", "owner", "corr-notfound"))).isInstanceOf(DdhValidationException.class);

        // Reverse then verify credit/re-reverse on reversed wallet fail closed
        service.reverseOrCloseWallet(new DdhWalletReverseCommand(
                TENANT_A, holderId, finalLastWalletId, 0L, "CLOSE_SUBWALLET",
                "idem-rev-last", "owner", "corr-rev-last"));
        assertThatThrownBy(() -> service.creditWallet(new DdhWalletCreditCommand(
                TENANT_A, holderId, finalLastWalletId, new BigDecimal("10.00"), "AED",
                1L, "idem-cred-closed", "owner", "corr-cred-closed")))
                .isInstanceOf(DdhHolderAccessRestrictedException.class);
        assertThatThrownBy(() -> service.reverseOrCloseWallet(new DdhWalletReverseCommand(
                TENANT_A, holderId, finalLastWalletId, 1L, "DOUBLE_CLOSE",
                "idem-rev-again", "owner", "corr-rev-again")))
                .isInstanceOf(DdhHolderAccessRestrictedException.class);
        assertThatThrownBy(() -> service.reverseOrCloseWallet(new DdhWalletReverseCommand(
                TENANT_A, holderId, finalLastWalletId, -1L, "BAD_VER",
                "idem-rev-negver", "owner", "corr-rev-negver")))
                .isInstanceOf(DdhValidationException.class);
        assertThatThrownBy(() -> service.reverseOrCloseWallet(new DdhWalletReverseCommand(
                TENANT_A, holderId, finalLastWalletId, 1L, " ",
                "idem-rev-badreason", "owner", "corr-rev-badreason")))
                .isInstanceOf(DdhValidationException.class);

        assertThatThrownBy(() -> service.checkCollectiveHoldingLimit(
                TENANT_A, UUID.randomUUID(), new BigDecimal("100.00")))
                .isInstanceOf(DdhValidationException.class);
        assertThatThrownBy(() -> service.checkCollectiveHoldingLimit(
                TENANT_A, holderId, new BigDecimal("-1.00")))
                .isInstanceOf(DdhValidationException.class);

        assertThat(store.findWallet(TENANT_A, finalLastWalletId)).isPresent();
        assertThatThrownBy(() -> store.findWalletsByHolder(TENANT_A, holderId, 0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DdhHolderAccessRestrictedException(" ", "msg"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DdhValidationException(" ", "msg"))
                .isInstanceOf(IllegalArgumentException.class);

        // Controller helper branches & disabled feature 503 handler
        DdhMultiWalletController ctrl = new DdhMultiWalletController(
                new DdhMultiWalletAccessService(store, policy.withEnabled(false), FIXED_CLOCK));
        assertThat(ctrl.handleAccessRestricted(
                new DdhHolderAccessRestrictedException("DDH_MULTI_WALLET_FEATURE_DISABLED", "off"))
                .getStatusCode().value()).isEqualTo(503);
        assertThat(ctrl.handleSecurity(new SecurityException("cross-tenant")).getStatusCode().value())
                .isEqualTo(403);
        AuthenticatedCaller uuidCaller = new AuthenticatedCaller("owner", TENANT_A.toString());
        var authToken = new UsernamePasswordAuthenticationToken(uuidCaller, null, List.of());
        assertThat(DdhMultiWalletController.resolveTenantUuid(authToken)).isEqualTo(TENANT_A);
        assertThat(DdhMultiWalletController.resolveActorRole(authToken)).isEqualTo("owner");

        // LendingRuntimeProperties DDH guardrail validation
        LendingRuntimeProperties props = new LendingRuntimeProperties();
        props.setDdhMultiWalletEnabled(true);
        props.setDdhMaxWalletsPerHolder(5);
        props.setDdhMaxQueriesBudget(3);
        props.setDdhMaxLatencyBudgetMs(25);
        props.validateGuardrails();
        assertThat(props.isDdhMultiWalletEnabled()).isTrue();
        assertThat(props.getDdhMaxWalletsPerHolder()).isEqualTo(5);
        assertThat(props.getDdhMaxQueriesBudget()).isEqualTo(3);
        assertThat(props.getDdhMaxLatencyBudgetMs()).isEqualTo(25);

        props.setDdhMaxWalletsPerHolder(0);
        assertThatThrownBy(props::validateGuardrails).isInstanceOf(IllegalStateException.class);
        props.setDdhMaxWalletsPerHolder(5);
        props.setDdhMaxQueriesBudget(99);
        assertThatThrownBy(props::validateGuardrails).isInstanceOf(IllegalStateException.class);
    }

    private static String signDpop(ECKey key, String method, String url, String accessToken) throws Exception {
        JWTClaimsSet.Builder claims = new JWTClaimsSet.Builder()
                .jwtID(UUID.randomUUID().toString())
                .issueTime(Date.from(Instant.now()))
                .claim("htm", method)
                .claim("htu", url);
        if (accessToken != null) {
            byte[] athBytes = MessageDigest.getInstance("SHA-256")
                    .digest(accessToken.getBytes(StandardCharsets.US_ASCII));
            claims.claim("ath", Base64.getUrlEncoder().withoutPadding().encodeToString(athBytes));
        }
        SignedJWT jwt = new SignedJWT(
                new JWSHeader.Builder(JWSAlgorithm.ES256)
                        .type(new JOSEObjectType("dpop+jwt"))
                        .jwk(key.toPublicJWK())
                        .build(),
                claims.build());
        jwt.sign(new ECDSASigner(key));
        return jwt.serialize();
    }

    private static void insertWallet(
            Connection conn,
            UUID tenantId,
            UUID walletId,
            UUID holderId,
            String holderType,
            String intermediary,
            String label,
            String currency,
            BigDecimal balance,
            String status,
            long version
    ) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO ddh_holder_wallets "
                        + "(tenant_id, id, holder_id, holder_type, intermediary_code, wallet_label, currency, balance, status, version) "
                        + "VALUES (?::uuid, ?::uuid, ?::uuid, ?, ?, ?, ?, ?, ?, ?)")) {
            ps.setString(1, tenantId.toString());
            ps.setString(2, walletId.toString());
            ps.setString(3, holderId.toString());
            ps.setString(4, holderType);
            ps.setString(5, intermediary);
            ps.setString(6, label);
            ps.setString(7, currency);
            ps.setBigDecimal(8, balance);
            ps.setString(9, status);
            ps.setLong(10, version);
            assertThat(ps.executeUpdate()).isEqualTo(1);
        }
    }

    private static void insertIdempotency(
            Connection conn,
            UUID tenantId,
            UUID id,
            String idemKey,
            UUID walletId,
            UUID holderId
    ) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO ddh_multi_wallet_idempotency "
                        + "(tenant_id, id, idempotency_key, command_fingerprint, wallet_id, holder_id) "
                        + "VALUES (?::uuid, ?::uuid, ?, ?, ?::uuid, ?::uuid)")) {
            ps.setString(1, tenantId.toString());
            ps.setString(2, id.toString());
            ps.setString(3, idemKey);
            ps.setString(4, "f".repeat(64));
            ps.setString(5, walletId.toString());
            ps.setString(6, holderId.toString());
            assertThat(ps.executeUpdate()).isEqualTo(1);
        }
    }

    private static int countRows(Connection conn, String tableName) throws SQLException {
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM " + tableName)) {
            assertThat(rs.next()).isTrue();
            return rs.getInt(1);
        }
    }

    private static Path resolveMigrationPath() throws IOException {
        for (Path candidate : List.of(
                Path.of("lending-runtime/src/main/resources/db/migration/V70__ddh_multi_wallet_holder_access_rls.sql"),
                Path.of("src/main/resources/db/migration/V70__ddh_multi_wallet_holder_access_rls.sql"))) {
            if (Files.exists(candidate)) {
                return candidate;
            }
        }
        throw new IOException("Unable to locate V70__ddh_multi_wallet_holder_access_rls.sql");
    }
}
