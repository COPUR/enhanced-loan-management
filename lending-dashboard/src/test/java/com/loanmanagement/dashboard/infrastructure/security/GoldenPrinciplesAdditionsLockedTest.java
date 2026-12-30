package com.loanmanagement.dashboard.infrastructure.security;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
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
import com.nimbusds.jose.proc.SecurityContext;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

/**
 * Locked acceptance test for enhanced-loan-management Golden Principles Additions
 * (RULE-DB-14, RULE-DB-07 addendum, RULE-SEC-10, RULE-SEC-11, RULE-DB-05).
 */
class GoldenPrinciplesAdditionsLockedTest {

    private static final String ISSUER = "https://auth.lend.example.test";
    private static final String AUDIENCE = "https://api.lend.example.test";
    private static final Instant FIXED_NOW = Instant.parse("2026-12-25T12:00:00Z");
    private static final Pattern SESSION_STATE_BAN = Pattern.compile(
            "(?i)\\b(SET\\s+LOCAL\\s+app\\.|LISTEN\\s+[a-z_]|NOTIFY\\s+[a-z_]|pg_advisory_lock\\s*\\()");

    @Test
    void ruleSec11MissingTenantClaimFailsClosedWith403InsteadOfDefaultTenant() throws Exception {
        RSAKey issuerKey = new RSAKeyGenerator(2048).keyID("locked-lend-as-1").generate();
        ECKey dpopKey = new ECKeyGenerator(Curve.P_256).keyID("locked-lend-dpop-1").generate();
        Fapi2DpopDashboardFilter filter = new Fapi2DpopDashboardFilter(
                new ObjectMapper(),
                new ImmutableJWKSet<SecurityContext>(new JWKSet(issuerKey.toPublicJWK())),
                ISSUER,
                AUDIENCE,
                Clock.fixed(FIXED_NOW, ZoneOffset.UTC));

        String accessToken = signAccessTokenWithoutTenant(issuerKey, dpopKey, "borrower-42", "lend.dashboard.read");
        String requestUrl = "http://localhost/api/v1/lend/metrics";
        String dpopProof = signDpop("GET", requestUrl, accessToken, dpopKey);

        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/lend/metrics");
        request.setScheme("http");
        request.setServerName("localhost");
        request.setServerPort(80);
        request.addHeader("Authorization", "DPoP " + accessToken);
        request.addHeader("DPoP", dpopProof);
        request.addHeader("X-FAPI-Interaction-ID", UUID.randomUUID().toString());
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter.doFilter(request, response, new MockFilterChain());

        assertThat(response.getStatus())
                .as("RULE-SEC-11: token without tenant_id claim and without verified X-Tenant-Id must fail closed 403")
                .isEqualTo(403);
    }

    @Test
    void ruleDb14ForceRlsFailClosedPoliciesCompositeKeysAndSetConfigAreEnforced() throws IOException {
        Path root = resolveRepoRoot();
        String allSql = concatMatching(root.resolve("src/main/resources/db/migration"), ".sql")
                + "\n" + concatMatching(root.resolve("lending-runtime/src/main/resources/db/migration"), ".sql")
                + "\n" + concatMatching(root.resolve("security/database"), ".sql")
                + "\n" + readIfPresent(root.resolve("scripts/init-uat-db.sql"));

        assertThat(allSql.toUpperCase(Locale.ROOT))
                .as("RULE-DB-14: migrations/SQL must declare NOSUPERUSER, NOBYPASSRLS, ENABLE and FORCE RLS")
                .contains("NOSUPERUSER")
                .contains("NOBYPASSRLS")
                .contains("ENABLE ROW LEVEL SECURITY")
                .contains("FORCE ROW LEVEL SECURITY");
        assertThat(allSql)
                .as("RULE-DB-14: RLS policies must fail closed via NULLIF(current_setting(...))")
                .contains("NULLIF(current_setting('app.current_tenant', true), '')::uuid");
        assertThat(allSql.toLowerCase(Locale.ROOT))
                .as("RULE-DB-14: fail-open USING (true) RLS policies must be removed")
                .doesNotContain("using (true)");
        assertThat(allSql.toLowerCase(Locale.ROOT))
                .as("RULE-DB-14: composite (tenant_id, ...) primary keys must be declared")
                .contains("primary key (tenant_id,");

        String runtimeJava = concatMatching(root.resolve("lending-runtime/src/main/java"), ".java");
        assertThat(runtimeJava)
                .as("RULE-DB-14: runtime persistence must invoke parameterized set_config('app.current_tenant', ...)")
                .contains("set_config('app.current_tenant'");
        assertThat(SESSION_STATE_BAN.matcher(runtimeJava).find())
                .as("RULE-DB-14/DB-07: string-built SET LOCAL, LISTEN/NOTIFY, or session advisory lock forbidden")
                .isFalse();
    }

    @Test
    void ruleDb07AddendumRuleSec10AndOpenInViewAreConfigured() throws IOException {
        Path root = resolveRepoRoot();
        String runtimeYml = readIfPresent(root.resolve("lending-runtime/src/main/resources/application.yml"));
        String infra = runtimeYml
                + "\n" + concatMatching(root.resolve("k8s"), ".yaml")
                + "\n" + concatMatching(root.resolve("deploy"), ".ini")
                + "\n" + concatMatching(root.resolve("deploy"), ".yml")
                + "\n" + readIfPresent(root.resolve("docker-compose.yml"));

        assertThat(runtimeYml)
                .as("RULE-DB-05: lending-runtime must set open-in-view: false")
                .contains("open-in-view: false");
        assertThat(infra)
                .as("RULE-DB-07 addendum: PostgreSQL TLS verify-full must be configured")
                .contains("verify-full");
        assertThat(infra)
                .as("RULE-DB-07 addendum: PgBouncer pool_mode = transaction must be configured")
                .contains("pool_mode");
        boolean preparedCompat = infra.contains("prepareThreshold=0")
                || infra.contains("max_prepared_statements");
        assertThat(preparedCompat)
                .as("RULE-DB-07 addendum: prepareThreshold=0 or max_prepared_statements required")
                .isTrue();

        String sqlAndRuntime = concatMatching(root.resolve("lending-runtime/src/main"), ".sql")
                + "\n" + concatMatching(root.resolve("src/main/resources/db/migration"), ".sql")
                + "\n" + concatMatching(root.resolve("lending-runtime/src/main/java"), ".java");
        boolean auditConfigured = sqlAndRuntime.toLowerCase(Locale.ROOT).contains("pgaudit")
                || (sqlAndRuntime.contains("REQUIRES_NEW")
                        && sqlAndRuntime.toLowerCase(Locale.ROOT).contains("audit"));
        assertThat(auditConfigured)
                .as("RULE-SEC-10: pgAudit extension or REQUIRES_NEW compliance audit hook required")
                .isTrue();
    }

    private static String signAccessTokenWithoutTenant(
            RSAKey issuerKey, ECKey dpopKey, String subject, String scope) throws Exception {
        String jkt = dpopKey.toPublicJWK().computeThumbprint().toString();
        JWTClaimsSet claims = new JWTClaimsSet.Builder()
                .subject(subject)
                .issuer(ISSUER)
                .audience(AUDIENCE)
                .issueTime(Date.from(FIXED_NOW))
                .expirationTime(Date.from(FIXED_NOW.plusSeconds(600)))
                .claim("scope", scope)
                .claim("cnf", Map.of("jkt", jkt))
                .build();
        JWSHeader header = new JWSHeader.Builder(JWSAlgorithm.RS256)
                .keyID(issuerKey.getKeyID())
                .type(new JOSEObjectType("at+jwt"))
                .build();
        SignedJWT jwt = new SignedJWT(header, claims);
        jwt.sign(new RSASSASigner(issuerKey));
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

    private static Path resolveRepoRoot() {
        Path cwd = Path.of("").toAbsolutePath();
        if (Files.isDirectory(cwd.resolve("lending-runtime"))) {
            return cwd;
        }
        Path parent = cwd.getParent();
        if (parent != null && Files.isDirectory(parent.resolve("lending-runtime"))) {
            return parent;
        }
        return cwd;
    }

    private static String readIfPresent(Path path) throws IOException {
        return Files.isRegularFile(path) ? Files.readString(path, StandardCharsets.UTF_8) : "";
    }

    private static String concatMatching(Path dir, String suffix) throws IOException {
        if (!Files.isDirectory(dir)) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        try (Stream<Path> walk = Files.walk(dir)) {
            List<Path> paths = walk.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().endsWith(suffix))
                    .sorted()
                    .toList();
            for (Path p : paths) {
                sb.append(Files.readString(p, StandardCharsets.UTF_8)).append('\n');
            }
        }
        return sb.toString();
    }
}
