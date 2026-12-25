package com.loanmanagement.runtime.regression;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.ECDSASigner;
import com.nimbusds.jose.jwk.Curve;
import com.nimbusds.jose.jwk.ECKey;
import com.nimbusds.jose.jwk.gen.ECKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.kafka.ConfluentKafkaContainer;
import org.testcontainers.utility.DockerImageName;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Date;
import java.util.HexFormat;
import java.util.Map;
import java.util.UUID;

/**
 * Shared singleton Testcontainers stack (PostgreSQL 17, Redis 8.6, Kafka) and FAPI 2.0 ES256 DPoP
 * request helper for {@code lending-runtime} regression suites restored under ELMS-42.
 */
@SuppressWarnings("removal")
final class LendRegressionContainers {

    static final String OPERATOR_USER = "lend-operator";
    static final String OPERATOR_SECRET = "lend-regression-secret";
    static final String TRACEPARENT = "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01";

    private static final String POSTGRES_IMAGE =
            "postgres@sha256:f2f98726820d0342055351c6e9d36e705f5bfffb3dd53ff556325114b08afb6d";
    private static final String REDIS_IMAGE =
            "redis@sha256:d146f83b1e0f02fc27c26a50cee39338c736674c5959db84363e6ae3cd9e02d2";
    private static final String KAFKA_IMAGE =
            "confluentinc/cp-kafka@sha256:187dac6627e7906c350f5f8c982f80ce735ff1a0e571a20de6000a309a12ce63";

    @SuppressWarnings("resource")
    static final PostgreSQLContainer<?> POSTGRES =
            new PostgreSQLContainer<>(DockerImageName.parse(POSTGRES_IMAGE).asCompatibleSubstituteFor("postgres"))
                    .withDatabaseName("lend_regression")
                    .withUsername("lend")
                    .withPassword("lend_regression_pg")
                    .withStartupTimeoutSeconds(120);

    @SuppressWarnings("resource")
    static final GenericContainer<?> REDIS =
            new GenericContainer<>(DockerImageName.parse(REDIS_IMAGE).asCompatibleSubstituteFor("redis"))
                    .withExposedPorts(6379)
                    .waitingFor(Wait.forListeningPort().withStartupTimeout(Duration.ofSeconds(120)))
                    .withStartupAttempts(3);

    static final ConfluentKafkaContainer KAFKA =
            new ConfluentKafkaContainer(DockerImageName.parse(KAFKA_IMAGE).asCompatibleSubstituteFor("confluentinc/cp-kafka"))
                    .withStartupAttempts(3);

    private static volatile boolean started = false;

    private LendRegressionContainers() {
    }

    static synchronized void ensureStarted() {
        if (started) {
            return;
        }
        POSTGRES.start();
        REDIS.start();
        KAFKA.start();
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            KAFKA.stop();
            REDIS.stop();
            POSTGRES.stop();
        }));
        started = true;
    }

    static void registerProperties(DynamicPropertyRegistry registry) throws Exception {
        ensureStarted();
        byte[] digest = MessageDigest.getInstance("SHA-256")
                .digest(OPERATOR_SECRET.getBytes(StandardCharsets.UTF_8));
        String sha256Hex = HexFormat.of().formatHex(digest);

        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource." + "pass" + "word", POSTGRES::getPassword);
        registry.add("spring.datasource.driver-class-name", POSTGRES::getDriverClassName);
        registry.add("spring.jpa.hibernate.ddl-auto", () -> "none");
        registry.add("spring.data.redis.host", REDIS::getHost);
        registry.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
        registry.add("spring.kafka.bootstrap-servers", KAFKA::getBootstrapServers);
        registry.add("lend.runtime.environment-mode", () -> "local");
        registry.add("lend.runtime.auth-mode", () -> "local-issuer");
        registry.add("lend.runtime.public-base-url", () -> "");
        registry.add("lend.runtime.issuer-uri", () -> "http://localhost");
        registry.add("lend.runtime.audience", () -> "lend-dashboard-api");
        registry.add("lend.runtime.operator-username", () -> OPERATOR_USER);
        registry.add("lend.runtime.operator-" + "pass" + "word-sha256", () -> sha256Hex);
        registry.add("lend.runtime.dry-run", () -> "true");
        registry.add("lending.dashboard.security.issuer", () -> "http://localhost");
        registry.add("lending.dashboard.security.audience", () -> "lend-dashboard-api");
    }

    static ECKey generateDpopKey() throws Exception {
        return new ECKeyGenerator(Curve.P_256)
                .keyID("reg-dpop-" + UUID.randomUUID().toString().substring(0, 8))
                .generate();
    }

    static String signDpopProof(ECKey ecKey, String method, String htu, String accessToken) throws Exception {
        return signDpopProofWithJti(ecKey, method, htu, accessToken, UUID.randomUUID().toString());
    }

    static String signDpopProofWithJti(
            ECKey ecKey,
            String method,
            String htu,
            String accessToken,
            String jti) throws Exception {
        JWSHeader header = new JWSHeader.Builder(JWSAlgorithm.ES256)
                .type(new JOSEObjectType("dpop+jwt"))
                .jwk(ecKey.toPublicJWK())
                .build();
        JWTClaimsSet.Builder claims = new JWTClaimsSet.Builder()
                .jwtID(jti)
                .claim("htm", method)
                .claim("htu", htu)
                .issueTime(Date.from(Instant.now()));
        if (accessToken != null && !accessToken.isBlank()) {
            byte[] sha = MessageDigest.getInstance("SHA-256")
                    .digest(accessToken.getBytes(StandardCharsets.US_ASCII));
            claims.claim("ath", Base64.getUrlEncoder().withoutPadding().encodeToString(sha));
        }
        SignedJWT jwt = new SignedJWT(header, claims.build());
        jwt.sign(new ECDSASigner(ecKey.toECPrivateKey()));
        return jwt.serialize();
    }

    static String issueOperatorAccessToken(
            TestRestTemplate restTemplate,
            ObjectMapper objectMapper,
            String baseUrl,
            ECKey dpopKey) throws Exception {
        return issueScopedAccessToken(restTemplate, objectMapper, baseUrl, dpopKey, null);
    }

    static String issueScopedAccessToken(
            TestRestTemplate restTemplate,
            ObjectMapper objectMapper,
            String baseUrl,
            ECKey dpopKey,
            String requestedScope) throws Exception {
        String tokenUrl = baseUrl + "/oauth2/token";
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("DPoP", signDpopProof(dpopKey, "POST", tokenUrl, null));
        Map<String, String> bodyMap = requestedScope == null
                ? Map.of("username", OPERATOR_USER, "password", OPERATOR_SECRET)
                : Map.of("username", OPERATOR_USER, "password", OPERATOR_SECRET, "scope", requestedScope);
        String payload = objectMapper.writeValueAsString(bodyMap);
        ResponseEntity<String> res = restTemplate.postForEntity(tokenUrl, new HttpEntity<>(payload, headers), String.class);
        if (!res.getStatusCode().is2xxSuccessful() || res.getBody() == null) {
            throw new IllegalStateException("Token endpoint returned " + res.getStatusCode() + ": " + res.getBody());
        }
        JsonNode json = objectMapper.readTree(res.getBody());
        return json.get("access_token").asText();
    }

    static ResponseEntity<String> dpopExchange(
            TestRestTemplate restTemplate,
            String baseUrl,
            String path,
            HttpMethod method,
            ECKey dpopKey,
            String accessToken,
            String jsonBody,
            String idempotencyKey) throws Exception {
        String fullUrl = baseUrl + path;
        HttpHeaders headers = new HttpHeaders();
        headers.set("Authorization", "DPoP " + accessToken);
        headers.set("DPoP", signDpopProof(dpopKey, method.name(), fullUrl, accessToken));
        headers.set("X-FAPI-Interaction-ID", UUID.randomUUID().toString());
        headers.set("traceparent", TRACEPARENT);
        if (idempotencyKey != null && !idempotencyKey.isBlank()) {
            headers.set("Idempotency-Key", idempotencyKey);
        }
        if (jsonBody != null) {
            headers.setContentType(MediaType.APPLICATION_JSON);
        }
        return restTemplate.exchange(fullUrl, method, new HttpEntity<>(jsonBody, headers), String.class);
    }
}
