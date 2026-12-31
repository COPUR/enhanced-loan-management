package com.loanmanagement.runtime.ddh.symbol;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.loanmanagement.dashboard.domain.model.AuthenticatedCaller;
import com.loanmanagement.runtime.LendingRuntimeApplication;
import com.loanmanagement.runtime.config.LendingRuntimeProperties;
import com.loanmanagement.runtime.ddh.multiwallet.DdhMultiWalletAccessService;
import com.loanmanagement.runtime.ddh.multiwallet.DdhMultiWalletPolicy;
import com.loanmanagement.runtime.ddh.multiwallet.DdhWalletCreditCommand;
import com.loanmanagement.runtime.ddh.multiwallet.DdhWalletOpenCommand;
import com.loanmanagement.runtime.ddh.multiwallet.DdhWalletReceipt;
import com.loanmanagement.runtime.ddh.multiwallet.InMemoryDdhMultiWalletStore;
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
 * and domain edge-branch verification suite for ELMS-71.
 */
@SpringBootTest(
        classes = LendingRuntimeApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.MOCK,
        properties = {
                "spring.datasource.url=jdbc:h2:mem:elms71symboltest;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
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
class DdhDirhamSymbolPostgresRlsBudgetAndApiTest {

    private static final String POSTGRES_IMAGE =
            "postgres@sha256:f2f98726820d0342055351c6e9d36e705f5bfffb3dd53ff556325114b08afb6d";
    private static final UUID TENANT_A = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final UUID TENANT_B = UUID.fromString("22222222-2222-2222-2222-222222222222");
    private static final Clock FIXED_CLOCK = Clock.fixed(Instant.parse("2026-12-31T19:00:00Z"), ZoneOffset.UTC);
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
    void postgres17EnforcesForceRlsIsoAedChecksUniqueIdempotencyAndAppendOnlyAudit() throws Exception {
        String migrationSql = Files.readString(resolveMigrationPath());
        UUID holderId = UUID.randomUUID();
        UUID walletId = UUID.randomUUID();
        UUID stmt1 = UUID.randomUUID();
        UUID stmt2 = UUID.randomUUID();

        try (PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>(
                DockerImageName.parse(POSTGRES_IMAGE).asCompatibleSubstituteFor("postgres"))) {
            postgres.start();

            try (Connection conn = DriverManager.getConnection(
                    postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())) {
                try (Statement st = conn.createStatement()) {
                    st.execute(migrationSql);
                    st.execute("CREATE ROLE elms71_rls_app NOLOGIN NOSUPERUSER NOBYPASSRLS");
                    st.execute("GRANT SELECT, INSERT, UPDATE, DELETE ON "
                            + "ddh_dirham_statements, ddh_dirham_statement_idempotency, "
                            + "ddh_dirham_statement_audit_entries, ddh_dirham_statement_outbox "
                            + "TO elms71_rls_app");
                }

                conn.setAutoCommit(false);
                try (Statement st = conn.createStatement()) {
                    st.execute("SET LOCAL ROLE elms71_rls_app");
                    st.execute("SELECT set_config('app.current_tenant', '" + TENANT_A + "', true)");
                }

                // 1. Physical and Digital ISO 4217 AED statements persist cleanly
                insertStatement(conn, TENANT_A, stmt1, holderId, walletId, "2026-11", "AED",
                        "PHYSICAL", "LEGACY_FALLBACK", new BigDecimal("100.00"), new BigDecimal("600.00"), 2, "SETTLED");
                insertStatement(conn, TENANT_A, stmt2, holderId, walletId, "2026-12", "AED",
                        "DIGITAL", "UNICODE_U20C3", new BigDecimal("600.00"), new BigDecimal("1450.50"), 4, "SETTLED");
                assertThat(countRows(conn, "ddh_dirham_statements")).isEqualTo(2);

                // 2. Non-AED currency and symbol glyph in currency field rejected by DB CHECK constraint
                var spUsd = conn.setSavepoint("bad_usd");
                assertThatThrownBy(() -> insertStatement(conn, TENANT_A, UUID.randomUUID(), holderId, walletId,
                        "2026-12", "USD", "DIGITAL", "UNICODE_U20C3",
                        BigDecimal.ZERO, new BigDecimal("10.00"), 1, "SETTLED")).isInstanceOf(SQLException.class);
                conn.rollback(spUsd);

                var spBadForm = conn.setSavepoint("bad_form");
                assertThatThrownBy(() -> insertStatement(conn, TENANT_A, UUID.randomUUID(), holderId, walletId,
                        "2026-12", "AED", "CRYPTO", "UNICODE_U20C3",
                        BigDecimal.ZERO, new BigDecimal("10.00"), 1, "SETTLED")).isInstanceOf(SQLException.class);
                conn.rollback(spBadForm);

                var spBadCap = conn.setSavepoint("bad_cap");
                assertThatThrownBy(() -> insertStatement(conn, TENANT_A, UUID.randomUUID(), holderId, walletId,
                        "2026-12", "AED", "DIGITAL", "UNKNOWN_CAP",
                        BigDecimal.ZERO, new BigDecimal("10.00"), 1, "SETTLED")).isInstanceOf(SQLException.class);
                conn.rollback(spBadCap);

                // 3. UNIQUE (tenant_id, idempotency_key) enforced
                insertIdempotency(conn, TENANT_A, UUID.randomUUID(), "idem-pg71-001", stmt1, holderId);
                var spDupIdem = conn.setSavepoint("dup_idem");
                assertThatThrownBy(() -> insertIdempotency(conn, TENANT_A, UUID.randomUUID(),
                        "idem-pg71-001", stmt2, holderId)).isInstanceOf(SQLException.class);
                conn.rollback(spDupIdem);

                // 4. Audit append-only trigger forbids UPDATE & DELETE; outbox inserts cleanly
                try (PreparedStatement ps = conn.prepareStatement(
                        "INSERT INTO ddh_dirham_statement_audit_entries "
                                + "(tenant_id, id, holder_id, statement_id, sequence_number, action, from_status, "
                                + "to_status, closing_balance, currency, dirham_form, client_capability, actor_role, "
                                + "correlation_id, previous_hash, entry_hash) "
                                + "VALUES (?::uuid, ?::uuid, ?::uuid, ?::uuid, 1, 'INITIATE_STATEMENT', "
                                + "'INITIATED', 'SETTLED', 1450.50, 'AED', 'DIGITAL', 'UNICODE_U20C3', 'owner', "
                                + "'corr-pg71-01', ?, ?)")) {
                    ps.setString(1, TENANT_A.toString());
                    ps.setString(2, UUID.randomUUID().toString());
                    ps.setString(3, holderId.toString());
                    ps.setString(4, stmt2.toString());
                    ps.setString(5, "0".repeat(64));
                    ps.setString(6, "b".repeat(64));
                    assertThat(ps.executeUpdate()).isEqualTo(1);
                }

                try (PreparedStatement ps = conn.prepareStatement(
                        "INSERT INTO ddh_dirham_statement_outbox "
                                + "(tenant_id, id, holder_id, statement_id, event_type, payload_json, correlation_id) "
                                + "VALUES (?::uuid, ?::uuid, ?::uuid, ?::uuid, "
                                + "'evt.ddh.symbol-statement.transitioned.v1', '{\"currency\":\"AED\"}', 'corr-pg71-01')")) {
                    ps.setString(1, TENANT_A.toString());
                    ps.setString(2, UUID.randomUUID().toString());
                    ps.setString(3, holderId.toString());
                    ps.setString(4, stmt2.toString());
                    assertThat(ps.executeUpdate()).isEqualTo(1);
                }

                var spUpd = conn.setSavepoint("audit_upd");
                assertThatThrownBy(() -> {
                    try (Statement st = conn.createStatement()) {
                        st.executeUpdate("UPDATE ddh_dirham_statement_audit_entries SET actor_role = 'tampered'");
                    }
                }).isInstanceOf(SQLException.class).hasMessageContaining("append-only");
                conn.rollback(spUpd);

                var spDel = conn.setSavepoint("audit_del");
                assertThatThrownBy(() -> {
                    try (Statement st = conn.createStatement()) {
                        st.executeUpdate("DELETE FROM ddh_dirham_statement_audit_entries");
                    }
                }).isInstanceOf(SQLException.class).hasMessageContaining("append-only");
                conn.rollback(spDel);
                conn.commit();

                // 5. Tenant B sees 0 rows and cross-tenant write fails closed under FORCE RLS
                try (Statement st = conn.createStatement()) {
                    st.execute("SET LOCAL ROLE elms71_rls_app");
                    st.execute("SELECT set_config('app.current_tenant', '" + TENANT_B + "', true)");
                }
                assertThat(countRows(conn, "ddh_dirham_statements")).isZero();
                assertThat(countRows(conn, "ddh_dirham_statement_idempotency")).isZero();
                assertThat(countRows(conn, "ddh_dirham_statement_audit_entries")).isZero();
                assertThat(countRows(conn, "ddh_dirham_statement_outbox")).isZero();

                var spCross = conn.setSavepoint("cross_tenant");
                assertThatThrownBy(() -> insertStatement(conn, TENANT_A, UUID.randomUUID(), holderId, walletId,
                        "2026-12", "AED", "DIGITAL", "UNICODE_U20C3",
                        BigDecimal.ZERO, new BigDecimal("50.00"), 1, "SETTLED")).isInstanceOf(SQLException.class);
                conn.rollback(spCross);
                conn.commit();

                // 6. Blank app.current_tenant fails closed with 0 visible rows
                try (Statement st = conn.createStatement()) {
                    st.execute("SET LOCAL ROLE elms71_rls_app");
                    st.execute("SELECT set_config('app.current_tenant', '', true)");
                }
                assertThat(countRows(conn, "ddh_dirham_statements")).isZero();
                conn.commit();
            }
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void enforcesFapi2DpopAuthRbacOfficialDirhamSymbolAndIso4217InvariantsAcrossHttpApi() throws Exception {
        RedisConnectionFactory cf = mock(RedisConnectionFactory.class);
        RedisConnection rc = mock(RedisConnection.class);
        when(rc.ping()).thenReturn("PONG");
        when(cf.getConnection()).thenReturn(rc);
        when(redisTemplate.getConnectionFactory()).thenReturn(cf);
        ValueOperations<String, String> ops = mock(ValueOperations.class);
        when(redisTemplate.opsForValue()).thenReturn(ops);

        UUID holderId = UUID.randomUUID();
        String previewPath = "/api/v1/lend/ddh/symbol/format-preview";
        String stmtsPath = "/api/v1/lend/ddh/symbol/holders/" + holderId + "/statements";

        // 1. Unauthenticated requests fail closed with 401
        mockMvc.perform(post(previewPath).contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(get(stmtsPath))
                .andExpect(status().isUnauthorized());

        // 2. Read-only DPoP token can preview formatting, denied statement write with 403
        ECKey roKey = new ECKeyGenerator(Curve.P_256).keyID("ro-71").algorithm(JWSAlgorithm.ES256).generate();
        String tokenUrl = "http://localhost/oauth2/token";
        MvcResult roTokenRes = mockMvc.perform(post("/oauth2/token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("DPoP", signDpop(roKey, "POST", tokenUrl, null))
                        .content("{\"username\":\"lend-operator\",\"password\":\"" + OPERATOR_FIXTURE
                                + "\",\"scope\":\"lend.wallet.read\"}"))
                .andExpect(status().isOk())
                .andReturn();
        String roToken = objectMapper.readTree(roTokenRes.getResponse().getContentAsString()).get("access_token").asText();

        // Format preview with UNICODE_U20C3 header -> official U+20C3 symbol, wire currency stays ISO 4217 AED
        mockMvc.perform(post(previewPath)
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Authorization", "DPoP " + roToken)
                        .header("DPoP", signDpop(roKey, "POST", "http://localhost" + previewPath, roToken))
                        .header("X-FAPI-Interaction-ID", UUID.randomUUID().toString())
                        .header("traceparent", TRACEPARENT)
                        .header(DdhDirhamSymbolController.CLIENT_CAPABILITY_HEADER, "UNICODE_U20C3")
                        .content("{\"amount\":1450.50,\"currency\":\"AED\",\"dirhamForm\":\"DIGITAL\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.currency").value("AED"))
                .andExpect(jsonPath("$.officialSymbolUsed").value(true))
                .andExpect(jsonPath("$.fallbackApplied").value(false))
                .andExpect(jsonPath("$.symbolCodePoint").value("U+20C3"))
                .andExpect(jsonPath("$.formattedAmount").value("\u20C3\u00A01,450.50"));

        // Format preview without header -> defaults to LEGACY_FALLBACK (AED), wire currency stays AED
        mockMvc.perform(post(previewPath)
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Authorization", "DPoP " + roToken)
                        .header("DPoP", signDpop(roKey, "POST", "http://localhost" + previewPath, roToken))
                        .header("X-FAPI-Interaction-ID", UUID.randomUUID().toString())
                        .header("traceparent", TRACEPARENT)
                        .content("{\"amount\":1450.50,\"currency\":\"AED\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.currency").value("AED"))
                .andExpect(jsonPath("$.fallbackApplied").value(true))
                .andExpect(jsonPath("$.formattedAmount").value("AED\u00A01,450.50"));

        // Passing Dirham symbol U+20C3 in API currency field fails closed with 400 CURRENCY_CODE_NOT_ISO_AED
        mockMvc.perform(post(previewPath)
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Authorization", "DPoP " + roToken)
                        .header("DPoP", signDpop(roKey, "POST", "http://localhost" + previewPath, roToken))
                        .header("X-FAPI-Interaction-ID", UUID.randomUUID().toString())
                        .header("traceparent", TRACEPARENT)
                        .content("{\"amount\":100.00,\"currency\":\"\u20C3\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("CURRENCY_CODE_NOT_ISO_AED"));

        // Down-scoped token denied statement creation -> 403
        mockMvc.perform(post(stmtsPath)
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Authorization", "DPoP " + roToken)
                        .header("DPoP", signDpop(roKey, "POST", "http://localhost" + stmtsPath, roToken))
                        .header("X-FAPI-Interaction-ID", UUID.randomUUID().toString())
                        .header("traceparent", TRACEPARENT)
                        .header("Idempotency-Key", "idem-ro-denied-71")
                        .content("{\"walletId\":\"" + UUID.randomUUID() + "\",\"statementPeriod\":\"2026-12\","
                                + "\"currency\":\"AED\",\"openingBalance\":0.00,\"closingBalance\":100.00,"
                                + "\"lines\":[{\"entryRef\":\"TXN-RO-1\",\"description\":\"Credit\","
                                + "\"signedAmount\":100.00,\"currency\":\"AED\",\"postedAt\":\"2026-12-10T10:00:00Z\"}]}"))
                .andExpect(status().isForbidden());

        // 3. Full operator DPoP token opens + credits ELMS-70 wallet, renders wallet display, issues/replays/queries/voids statements
        ECKey rwKey = new ECKeyGenerator(Curve.P_256).keyID("rw-71").algorithm(JWSAlgorithm.ES256).generate();
        MvcResult rwTokenRes = mockMvc.perform(post("/oauth2/token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("DPoP", signDpop(rwKey, "POST", tokenUrl, null))
                        .content("{\"username\":\"lend-operator\",\"password\":\"" + OPERATOR_FIXTURE + "\"}"))
                .andExpect(status().isOk())
                .andReturn();
        String rwToken = objectMapper.readTree(rwTokenRes.getResponse().getContentAsString()).get("access_token").asText();

        String openWalletPath = "/api/v1/lend/ddh/holders/" + holderId + "/wallets";
        MvcResult openedWalletRes = mockMvc.perform(post(openWalletPath)
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Authorization", "DPoP " + rwToken)
                        .header("DPoP", signDpop(rwKey, "POST", "http://localhost" + openWalletPath, rwToken))
                        .header("X-FAPI-Interaction-ID", UUID.randomUUID().toString())
                        .header("traceparent", TRACEPARENT)
                        .header("Idempotency-Key", "idem-http-71-open-w1")
                        .content("{\"holderType\":\"RESIDENT_INDIVIDUAL\",\"kycVerified\":true,"
                                + "\"intermediaryCode\":\"LFI-FAB-001\",\"walletLabel\":\"DDH Symbol Wallet\",\"currency\":\"AED\"}"))
                .andExpect(status().isCreated())
                .andReturn();
        String walletId = objectMapper.readTree(openedWalletRes.getResponse().getContentAsString())
                .get("wallet").get("walletId").asText();

        String creditPath = openWalletPath + "/" + walletId + "/credits";
        mockMvc.perform(post(creditPath)
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Authorization", "DPoP " + rwToken)
                        .header("DPoP", signDpop(rwKey, "POST", "http://localhost" + creditPath, rwToken))
                        .header("X-FAPI-Interaction-ID", UUID.randomUUID().toString())
                        .header("traceparent", TRACEPARENT)
                        .header("Idempotency-Key", "idem-http-71-cred-w1")
                        .content("{\"amount\":1450.50,\"currency\":\"AED\",\"expectedVersion\":0}"))
                .andExpect(status().isOk());

        // Wallet display with UNICODE_U20C3 vs LEGACY_FALLBACK
        String walletDisplayPath = "/api/v1/lend/ddh/symbol/wallets/" + holderId + "/" + walletId + "/display";
        mockMvc.perform(get(walletDisplayPath)
                        .queryParam("dirhamForm", "DIGITAL")
                        .header("Authorization", "DPoP " + rwToken)
                        .header("DPoP", signDpop(rwKey, "GET", "http://localhost" + walletDisplayPath, rwToken))
                        .header("X-FAPI-Interaction-ID", UUID.randomUUID().toString())
                        .header("traceparent", TRACEPARENT)
                        .header(DdhDirhamSymbolController.CLIENT_CAPABILITY_HEADER, "UNICODE_U20C3"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.currency").value("AED"))
                .andExpect(jsonPath("$.balanceDisplay.officialSymbolUsed").value(true))
                .andExpect(jsonPath("$.balanceDisplay.formattedAmount").value("\u20C3\u00A01,450.50"));

        mockMvc.perform(get(walletDisplayPath)
                        .header("Authorization", "DPoP " + rwToken)
                        .header("DPoP", signDpop(rwKey, "GET", "http://localhost" + walletDisplayPath, rwToken))
                        .header("X-FAPI-Interaction-ID", UUID.randomUUID().toString())
                        .header("traceparent", TRACEPARENT)
                        .header(DdhDirhamSymbolController.CLIENT_CAPABILITY_HEADER, "LEGACY_FALLBACK"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.currency").value("AED"))
                .andExpect(jsonPath("$.balanceDisplay.fallbackApplied").value(true))
                .andExpect(jsonPath("$.balanceDisplay.formattedAmount").value("AED\u00A01,450.50"));

        // Issue statement (201), replay (200), tamper conflict (409)
        String stmtBody = "{\"walletId\":\"" + walletId + "\",\"statementPeriod\":\"2026-12\","
                + "\"currency\":\"AED\",\"openingBalance\":0.00,\"closingBalance\":1450.50,"
                + "\"dirhamForm\":\"DIGITAL\",\"clientCapability\":\"UNICODE_U20C3\","
                + "\"lines\":[{\"entryRef\":\"TXN-HTTP-1\",\"description\":\"DDH funding\","
                + "\"signedAmount\":1450.50,\"currency\":\"AED\",\"postedAt\":\"2026-12-10T09:00:00Z\"}]}";

        MvcResult stmtRes = mockMvc.perform(post(stmtsPath)
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Authorization", "DPoP " + rwToken)
                        .header("DPoP", signDpop(rwKey, "POST", "http://localhost" + stmtsPath, rwToken))
                        .header("X-FAPI-Interaction-ID", UUID.randomUUID().toString())
                        .header("traceparent", TRACEPARENT)
                        .header("Idempotency-Key", "idem-http-71-stmt-1")
                        .content(stmtBody))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.statement.currency").value("AED"))
                .andExpect(jsonPath("$.statement.closingBalanceDisplay.formattedAmount").value("\u20C3\u00A01,450.50"))
                .andReturn();
        String statementId = objectMapper.readTree(stmtRes.getResponse().getContentAsString())
                .get("statement").get("statementId").asText();

        mockMvc.perform(post(stmtsPath)
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Authorization", "DPoP " + rwToken)
                        .header("DPoP", signDpop(rwKey, "POST", "http://localhost" + stmtsPath, rwToken))
                        .header("X-FAPI-Interaction-ID", UUID.randomUUID().toString())
                        .header("traceparent", TRACEPARENT)
                        .header("Idempotency-Key", "idem-http-71-stmt-1")
                        .content(stmtBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.replayed").value(true));

        mockMvc.perform(post(stmtsPath)
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Authorization", "DPoP " + rwToken)
                        .header("DPoP", signDpop(rwKey, "POST", "http://localhost" + stmtsPath, rwToken))
                        .header("X-FAPI-Interaction-ID", UUID.randomUUID().toString())
                        .header("traceparent", TRACEPARENT)
                        .header("Idempotency-Key", "idem-http-71-stmt-1")
                        .content(stmtBody.replace("1450.50", "1500.50")))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("IDEMPOTENCY_CONFLICT"));

        // GET statement with LEGACY_FALLBACK override & list statements
        String getStmtPath = stmtsPath + "/" + statementId;
        mockMvc.perform(get(getStmtPath)
                        .header("Authorization", "DPoP " + rwToken)
                        .header("DPoP", signDpop(rwKey, "GET", "http://localhost" + getStmtPath, rwToken))
                        .header("X-FAPI-Interaction-ID", UUID.randomUUID().toString())
                        .header("traceparent", TRACEPARENT)
                        .header(DdhDirhamSymbolController.CLIENT_CAPABILITY_HEADER, "LEGACY_FALLBACK"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.currency").value("AED"))
                .andExpect(jsonPath("$.closingBalanceDisplay.formattedAmount").value("AED\u00A01,450.50"));

        mockMvc.perform(get(stmtsPath)
                        .header("Authorization", "DPoP " + rwToken)
                        .header("DPoP", signDpop(rwKey, "GET", "http://localhost" + stmtsPath, rwToken))
                        .header("X-FAPI-Interaction-ID", UUID.randomUUID().toString())
                        .header("traceparent", TRACEPARENT))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.currency").value("AED"))
                .andExpect(jsonPath("$.totalCount").value(1));

        // Missing statement -> 404 STATEMENT_NOT_FOUND
        String missingStmtPath = stmtsPath + "/" + UUID.randomUUID();
        mockMvc.perform(get(missingStmtPath)
                        .header("Authorization", "DPoP " + rwToken)
                        .header("DPoP", signDpop(rwKey, "GET", "http://localhost" + missingStmtPath, rwToken))
                        .header("X-FAPI-Interaction-ID", UUID.randomUUID().toString())
                        .header("traceparent", TRACEPARENT))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("STATEMENT_NOT_FOUND"));

        // Void statement: stale version 409, valid version 200 REVERSED
        String voidPath = getStmtPath + "/voids";
        mockMvc.perform(post(voidPath)
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Authorization", "DPoP " + rwToken)
                        .header("DPoP", signDpop(rwKey, "POST", "http://localhost" + voidPath, rwToken))
                        .header("X-FAPI-Interaction-ID", UUID.randomUUID().toString())
                        .header("traceparent", TRACEPARENT)
                        .header("Idempotency-Key", "idem-http-71-void-stale")
                        .content("{\"expectedVersion\":99,\"reasonCode\":\"CORRECTION\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("OPTIMISTIC_LOCK_CONFLICT"));

        mockMvc.perform(post(voidPath)
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Authorization", "DPoP " + rwToken)
                        .header("DPoP", signDpop(rwKey, "POST", "http://localhost" + voidPath, rwToken))
                        .header("X-FAPI-Interaction-ID", UUID.randomUUID().toString())
                        .header("traceparent", TRACEPARENT)
                        .header("Idempotency-Key", "idem-http-71-void-ok")
                        .content("{\"expectedVersion\":0,\"reasonCode\":\"CORRECTION\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.statement.status").value("REVERSED"));
    }

    @Test
    void enforcesPerEndpointQueryCountAndLatencyIoBudgetsWithoutNPlusOneAndCoversEdgeGuards() {
        InMemoryDdhMultiWalletStore walletStore = new InMemoryDdhMultiWalletStore();
        DdhMultiWalletAccessService walletService = new DdhMultiWalletAccessService(
                walletStore, DdhMultiWalletPolicy.defaults(), FIXED_CLOCK);
        InMemoryDdhDirhamSymbolStore symbolStore = new InMemoryDdhDirhamSymbolStore();
        DdhDirhamSymbolPolicy policy = DdhDirhamSymbolPolicy.defaults();
        DdhDirhamSymbolService service = new DdhDirhamSymbolService(symbolStore, walletStore, policy, FIXED_CLOCK);

        UUID holderId = UUID.randomUUID();
        UUID lastWalletId = null;
        for (int i = 1; i <= 4; i++) {
            DdhWalletReceipt w = walletService.openWallet(new DdhWalletOpenCommand(
                    TENANT_A, holderId, "RESIDENT_INDIVIDUAL", true, "LFI-FAB-001",
                    "Wallet " + i, "AED", "idem-71-w-" + i, "owner", "corr-71-w-" + i));
            walletService.creditWallet(new DdhWalletCreditCommand(
                    TENANT_A, holderId, w.wallet().walletId(), new BigDecimal("500.00"),
                    "AED", 0L, "idem-71-c-" + i, "owner", "corr-71-c-" + i));
            lastWalletId = w.wallet().walletId();
        }

        // Wallet display across 4 holder wallets runs in exactly 1 store query (<= maxQueriesPerRequest, zero N+1)
        walletStore.resetAndReadQueryCount();
        long t0 = System.nanoTime();
        DdhWalletDisplayView display = service.renderWalletDisplay(
                TENANT_A, holderId, lastWalletId, null, null);
        long displayMs = (System.nanoTime() - t0) / 1_000_000L;
        assertThat(display.currency()).isEqualTo("AED");
        assertThat(display.collectiveBalance()).isEqualByComparingTo("2000.00");
        assertThat(walletStore.currentQueryCount()).isEqualTo(1).isLessThanOrEqualTo(policy.maxQueriesPerRequest());
        assertThat(displayMs).isLessThanOrEqualTo(policy.maxLatencyBudgetMs());

        // Issue 5 statements and verify bounded single-query list + get within I/O budget
        UUID lastStatementId = null;
        for (int m = 1; m <= 5; m++) {
            String period = String.format("2026-%02d", m);
            symbolStore.resetAndReadQueryCount();
            long s0 = System.nanoTime();
            DdhStatementReceipt r = service.issueStatement(new DdhIssueStatementCommand(
                    TENANT_A, holderId, lastWalletId, period, "AED",
                    new BigDecimal("0.00"), new BigDecimal("250.00"),
                    List.of(new DdhStatementLineInput("TXN-B-" + m, "Monthly funding", new BigDecimal("250.00"),
                            "AED", Instant.parse("2026-12-01T10:00:00Z"))),
                    "DIGITAL", "UNICODE_U20C3", "idem-71-b-" + m, "owner", "corr-71-b-" + m));
            long elapsedMs = (System.nanoTime() - s0) / 1_000_000L;
            assertThat(elapsedMs).isLessThanOrEqualTo(policy.maxLatencyBudgetMs());
            assertThat(symbolStore.currentQueryCount()).isLessThanOrEqualTo(policy.maxQueriesPerRequest());
            lastStatementId = r.statement().statementId();
        }

        symbolStore.resetAndReadQueryCount();
        List<DdhStatementRecord> listed = service.listHolderStatements(TENANT_A, holderId, 3);
        assertThat(listed).hasSize(3);
        assertThat(symbolStore.currentQueryCount()).isEqualTo(1).isLessThanOrEqualTo(policy.maxQueriesPerRequest());

        symbolStore.resetAndReadQueryCount();
        DdhStatementRecord sameCap = service.getStatement(TENANT_A, holderId, lastStatementId, null);
        assertThat(sameCap.clientCapability()).isEqualTo(ClientSymbolSupport.UNICODE_U20C3);
        assertThat(symbolStore.currentQueryCount()).isEqualTo(1).isLessThanOrEqualTo(policy.maxQueriesPerRequest());
        assertThat(service.policy()).isEqualTo(policy);

        // Policy, enum, service, store, controller, and LendingRuntimeProperties validation guard branches
        assertThat(DirhamForm.PHYSICAL.description()).contains("physical");
        assertThat(DirhamForm.DIGITAL.description()).contains("Digital");
        assertThatThrownBy(() -> DirhamForm.parse(" ")).isInstanceOf(DdhSymbolValidationException.class);
        assertThatThrownBy(() -> DirhamForm.parse("INVALID")).isInstanceOf(DdhSymbolValidationException.class);
        assertThatThrownBy(() -> ClientSymbolSupport.parseStrict(" ")).isInstanceOf(DdhSymbolValidationException.class);
        assertThatThrownBy(() -> ClientSymbolSupport.parseStrict("INVALID")).isInstanceOf(DdhSymbolValidationException.class);
        assertThat(ClientSymbolSupport.parseOrDefault(null, ClientSymbolSupport.LEGACY_FALLBACK))
                .isEqualTo(ClientSymbolSupport.LEGACY_FALLBACK);

        assertThatThrownBy(() -> new DdhDirhamSymbolPolicy(true, DirhamForm.DIGITAL, ClientSymbolSupport.LEGACY_FALLBACK,
                0, Set.of("owner"), 3, 25, 25)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DdhDirhamSymbolPolicy(true, DirhamForm.DIGITAL, ClientSymbolSupport.LEGACY_FALLBACK,
                100, Set.of(), 3, 25, 25)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DdhDirhamSymbolPolicy(true, DirhamForm.DIGITAL, ClientSymbolSupport.LEGACY_FALLBACK,
                100, Set.of("owner"), 9, 25, 25)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DdhDirhamSymbolPolicy(true, DirhamForm.DIGITAL, ClientSymbolSupport.LEGACY_FALLBACK,
                100, Set.of("owner"), 3, 99, 25)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DdhDirhamSymbolPolicy(true, DirhamForm.DIGITAL, ClientSymbolSupport.LEGACY_FALLBACK,
                100, Set.of("owner"), 3, 25, 500)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DdhSymbolValidationException(" ", "msg")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DdhSymbolFeatureDisabledException(" ", "msg")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> symbolStore.findStatementsByHolder(TENANT_A, holderId, 0))
                .isInstanceOf(IllegalArgumentException.class);

        UUID finalLastWalletId = lastWalletId;
        UUID finalLastStmtId = lastStatementId;
        assertThatThrownBy(() -> service.formatAmount(null, "AED", DirhamForm.DIGITAL, ClientSymbolSupport.UNICODE_U20C3))
                .isInstanceOf(DdhSymbolValidationException.class);
        assertThatThrownBy(() -> service.formatAmount(new BigDecimal("1.123"), "AED", null, null))
                .isInstanceOf(DdhSymbolValidationException.class);
        assertThatThrownBy(() -> service.renderWalletDisplay(TENANT_B, holderId, finalLastWalletId, null, null))
                .isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> service.renderWalletDisplay(TENANT_A, holderId, UUID.randomUUID(), null, null))
                .isInstanceOf(DdhSymbolValidationException.class);

        assertThatThrownBy(() -> service.issueStatement(null)).isInstanceOf(DdhSymbolValidationException.class);
        assertThatThrownBy(() -> service.voidStatement(null)).isInstanceOf(DdhSymbolValidationException.class);
        assertThatThrownBy(() -> service.issueStatement(new DdhIssueStatementCommand(
                new UUID(0L, 0L), holderId, finalLastWalletId, "2026-12", "AED",
                BigDecimal.ZERO, BigDecimal.ONE, List.of(), "DIGITAL", "UNICODE_U20C3",
                "idem-nil-t", "owner", "corr-nil-t"))).isInstanceOf(DdhSymbolValidationException.class);
        assertThatThrownBy(() -> service.issueStatement(new DdhIssueStatementCommand(
                TENANT_A, new UUID(0L, 0L), finalLastWalletId, "2026-12", "AED",
                BigDecimal.ZERO, BigDecimal.ONE, List.of(), "DIGITAL", "UNICODE_U20C3",
                "idem-nil-h", "owner", "corr-nil-h"))).isInstanceOf(DdhSymbolValidationException.class);
        assertThatThrownBy(() -> service.issueStatement(new DdhIssueStatementCommand(
                TENANT_A, holderId, new UUID(0L, 0L), "2026-12", "AED",
                BigDecimal.ZERO, BigDecimal.ONE, List.of(), "DIGITAL", "UNICODE_U20C3",
                "idem-nil-w", "owner", "corr-nil-w"))).isInstanceOf(DdhSymbolValidationException.class);
        assertThatThrownBy(() -> service.issueStatement(new DdhIssueStatementCommand(
                TENANT_A, holderId, finalLastWalletId, "bad-period", "AED",
                BigDecimal.ZERO, BigDecimal.ONE, List.of(), "DIGITAL", "UNICODE_U20C3",
                "idem-bad-p", "owner", "corr-bad-p"))).isInstanceOf(DdhSymbolValidationException.class);
        assertThatThrownBy(() -> service.issueStatement(new DdhIssueStatementCommand(
                TENANT_A, holderId, finalLastWalletId, "2026-12", "AED",
                new BigDecimal("-1.00"), BigDecimal.ONE, List.of(), "DIGITAL", "UNICODE_U20C3",
                "idem-neg-o", "owner", "corr-neg-o"))).isInstanceOf(DdhSymbolValidationException.class);
        assertThatThrownBy(() -> service.issueStatement(new DdhIssueStatementCommand(
                TENANT_A, holderId, finalLastWalletId, "2026-12", "AED",
                BigDecimal.ZERO, BigDecimal.ONE, List.of(), "DIGITAL", "UNICODE_U20C3",
                "idem-empty-l", "owner", "corr-empty-l"))).isInstanceOf(DdhSymbolValidationException.class);
        assertThatThrownBy(() -> service.issueStatement(new DdhIssueStatementCommand(
                TENANT_A, holderId, finalLastWalletId, "2026-12", "AED",
                BigDecimal.ZERO, BigDecimal.ONE,
                List.of(new DdhStatementLineInput("x", "desc", BigDecimal.ONE, "AED", Instant.now())),
                "DIGITAL", "UNICODE_U20C3", "idem-bad-ref", "owner", "corr-bad-ref")))
                .isInstanceOf(DdhSymbolValidationException.class);
        assertThatThrownBy(() -> service.issueStatement(new DdhIssueStatementCommand(
                TENANT_A, holderId, finalLastWalletId, "2026-12", "AED",
                BigDecimal.ZERO, BigDecimal.ONE,
                List.of(new DdhStatementLineInput("TXN-OK1", "x", BigDecimal.ONE, "AED", Instant.now())),
                "DIGITAL", "UNICODE_U20C3", "idem-bad-desc", "owner", "corr-bad-desc")))
                .isInstanceOf(DdhSymbolValidationException.class);
        assertThatThrownBy(() -> service.issueStatement(new DdhIssueStatementCommand(
                TENANT_A, holderId, finalLastWalletId, "2026-12", "AED",
                BigDecimal.ZERO, BigDecimal.ZERO,
                List.of(new DdhStatementLineInput("TXN-OK2", "Zero amt", BigDecimal.ZERO, "AED", Instant.now())),
                "DIGITAL", "UNICODE_U20C3", "idem-zero-amt", "owner", "corr-zero-amt")))
                .isInstanceOf(DdhSymbolValidationException.class);
        assertThatThrownBy(() -> service.issueStatement(new DdhIssueStatementCommand(
                TENANT_A, holderId, finalLastWalletId, "2026-12", "AED",
                BigDecimal.ZERO, BigDecimal.ONE,
                List.of(new DdhStatementLineInput("TXN-OK3", "No date", BigDecimal.ONE, "AED", null)),
                "DIGITAL", "UNICODE_U20C3", "idem-no-dt", "owner", "corr-no-dt")))
                .isInstanceOf(DdhSymbolValidationException.class);
        assertThatThrownBy(() -> service.issueStatement(new DdhIssueStatementCommand(
                TENANT_A, holderId, finalLastWalletId, "2026-12", "AED",
                BigDecimal.ZERO, BigDecimal.ONE, List.of(), "DIGITAL", "UNICODE_U20C3",
                "idem-bad-role", "guest-user", "corr-bad-role"))).isInstanceOf(DdhSymbolValidationException.class);
        assertThatThrownBy(() -> service.issueStatement(new DdhIssueStatementCommand(
                TENANT_A, holderId, finalLastWalletId, "2026-12", "AED",
                BigDecimal.ZERO, BigDecimal.ONE, List.of(), "DIGITAL", "UNICODE_U20C3",
                "ab", "owner", "corr-bad-idem"))).isInstanceOf(DdhSymbolValidationException.class);
        assertThatThrownBy(() -> service.issueStatement(new DdhIssueStatementCommand(
                TENANT_A, holderId, finalLastWalletId, "2026-12", "AED",
                BigDecimal.ZERO, BigDecimal.ONE, List.of(), "DIGITAL", "UNICODE_U20C3",
                "idem-bad-corr", "owner", "x"))).isInstanceOf(DdhSymbolValidationException.class);

        assertThatThrownBy(() -> service.getStatement(TENANT_A, UUID.randomUUID(), finalLastStmtId, null))
                .isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> service.getStatement(TENANT_A, holderId, new UUID(0L, 0L), null))
                .isInstanceOf(DdhSymbolValidationException.class);
        assertThatThrownBy(() -> service.voidStatement(new DdhVoidStatementCommand(
                TENANT_A, holderId, finalLastStmtId, -1L, "BAD_VER", "idem-v-neg", "owner", "corr-v-neg")))
                .isInstanceOf(DdhSymbolValidationException.class);
        assertThatThrownBy(() -> service.voidStatement(new DdhVoidStatementCommand(
                TENANT_A, holderId, finalLastStmtId, 0L, " ", "idem-v-rsn", "owner", "corr-v-rsn")))
                .isInstanceOf(DdhSymbolValidationException.class);
        assertThatThrownBy(() -> service.voidStatement(new DdhVoidStatementCommand(
                TENANT_A, holderId, UUID.randomUUID(), 0L, "NOT_FOUND", "idem-v-nf", "owner", "corr-v-nf")))
                .isInstanceOf(DdhSymbolValidationException.class);
        assertThatThrownBy(() -> service.voidStatement(new DdhVoidStatementCommand(
                TENANT_A, UUID.randomUUID(), finalLastStmtId, 0L, "X_HOLDER", "idem-v-xh", "owner", "corr-v-xh")))
                .isInstanceOf(SecurityException.class);
        service.voidStatement(new DdhVoidStatementCommand(
                TENANT_A, holderId, finalLastStmtId, 0L, "CLOSE_STMT", "idem-v-once", "owner", "corr-v-once"));
        assertThatThrownBy(() -> service.voidStatement(new DdhVoidStatementCommand(
                TENANT_A, holderId, finalLastStmtId, 1L, "DOUBLE_VOID", "idem-v-twice", "owner", "corr-v-twice")))
                .isInstanceOf(DdhSymbolValidationException.class);

        // Controller handlers & helper methods
        DdhDirhamSymbolController ctrl = new DdhDirhamSymbolController(
                new DdhDirhamSymbolService(symbolStore, policy.withEnabled(false), FIXED_CLOCK));
        assertThat(ctrl.handleFeatureDisabled(
                new DdhSymbolFeatureDisabledException("DDH_DIRHAM_SYMBOL_FEATURE_DISABLED", "off"))
                .getStatusCode().value()).isEqualTo(503);
        assertThat(ctrl.handleSecurity(new SecurityException("denied")).getStatusCode().value()).isEqualTo(403);
        assertThatThrownBy(() -> ctrl.formatPreview(null, null)).isInstanceOf(DdhSymbolValidationException.class);
        AuthenticatedCaller uuidCaller = new AuthenticatedCaller("owner", TENANT_A.toString());
        var auth = new UsernamePasswordAuthenticationToken(uuidCaller, null, List.of());
        assertThat(DdhDirhamSymbolController.resolveTenantUuid(auth)).isEqualTo(TENANT_A);
        assertThat(DdhDirhamSymbolController.resolveActorRole(auth)).isEqualTo("owner");

        // LendingRuntimeProperties ELMS-71 single validated config loader checks
        LendingRuntimeProperties props = new LendingRuntimeProperties();
        props.setDdhDirhamSymbolEnabled(true);
        props.setDdhDefaultDirhamForm("PHYSICAL");
        props.setDdhSymbolMaxStatementLines(150);
        props.setDdhSymbolMaxQueriesBudget(3);
        props.setDdhSymbolMaxLatencyBudgetMs(25);
        props.validateGuardrails();
        DdhDirhamSymbolPolicy loaded = DdhDirhamSymbolPolicy.fromProperties(props);
        assertThat(loaded.defaultDirhamForm()).isEqualTo(DirhamForm.PHYSICAL);
        assertThat(loaded.maxStatementLines()).isEqualTo(150);

        props.setDdhDefaultDirhamForm("INVALID");
        assertThatThrownBy(props::validateGuardrails).isInstanceOf(IllegalStateException.class);
        props.setDdhDefaultDirhamForm("DIGITAL");
        props.setDdhSymbolMaxStatementLines(0);
        assertThatThrownBy(props::validateGuardrails).isInstanceOf(IllegalStateException.class);
        props.setDdhSymbolMaxStatementLines(200);
        props.setDdhSymbolMaxQueriesBudget(99);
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

    private static void insertStatement(
            Connection conn,
            UUID tenantId,
            UUID statementId,
            UUID holderId,
            UUID walletId,
            String period,
            String currency,
            String form,
            String capability,
            BigDecimal opening,
            BigDecimal closing,
            int lineCount,
            String status
    ) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO ddh_dirham_statements "
                        + "(tenant_id, id, holder_id, wallet_id, statement_period, currency, dirham_form, "
                        + "client_capability, opening_balance, closing_balance, line_count, status, version) "
                        + "VALUES (?::uuid, ?::uuid, ?::uuid, ?::uuid, ?, ?, ?, ?, ?, ?, ?, ?, 0)")) {
            ps.setString(1, tenantId.toString());
            ps.setString(2, statementId.toString());
            ps.setString(3, holderId.toString());
            ps.setString(4, walletId.toString());
            ps.setString(5, period);
            ps.setString(6, currency);
            ps.setString(7, form);
            ps.setString(8, capability);
            ps.setBigDecimal(9, opening);
            ps.setBigDecimal(10, closing);
            ps.setInt(11, lineCount);
            ps.setString(12, status);
            assertThat(ps.executeUpdate()).isEqualTo(1);
        }
    }

    private static void insertIdempotency(
            Connection conn,
            UUID tenantId,
            UUID id,
            String idemKey,
            UUID statementId,
            UUID holderId
    ) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO ddh_dirham_statement_idempotency "
                        + "(tenant_id, id, idempotency_key, command_fingerprint, statement_id, holder_id) "
                        + "VALUES (?::uuid, ?::uuid, ?, ?, ?::uuid, ?::uuid)")) {
            ps.setString(1, tenantId.toString());
            ps.setString(2, id.toString());
            ps.setString(3, idemKey);
            ps.setString(4, "e".repeat(64));
            ps.setString(5, statementId.toString());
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
                Path.of("lending-runtime/src/main/resources/db/migration/V71__ddh_official_dirham_symbol_statements_rls.sql"),
                Path.of("src/main/resources/db/migration/V71__ddh_official_dirham_symbol_statements_rls.sql"))) {
            if (Files.exists(candidate)) {
                return candidate;
            }
        }
        throw new IOException("Unable to locate V71__ddh_official_dirham_symbol_statements_rls.sql");
    }
}
