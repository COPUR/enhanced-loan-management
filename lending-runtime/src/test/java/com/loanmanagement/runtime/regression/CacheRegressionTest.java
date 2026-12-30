package com.loanmanagement.runtime.regression;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.loanmanagement.dashboard.domain.model.HitlApprovalStatus;
import com.loanmanagement.dashboard.domain.model.HitlCreditOffer;
import com.loanmanagement.dashboard.domain.port.DashboardIdempotencyPort;
import com.loanmanagement.marketplace.application.port.MarketplaceIdempotencyPort;
import com.loanmanagement.runtime.LendingRuntimeApplication;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureTestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Redis Cache Regression Suite restored from {@code archive/backup-code} (ELMS-42) against
 * real Testcontainers Redis. Verifies live health connectivity, idempotency cache write/TTL,
 * cache invalidation fallback to PostgreSQL, and concurrent Redis read/write latency.
 */
@SuppressWarnings("removal")
@AutoConfigureTestRestTemplate
@SpringBootTest(classes = LendingRuntimeApplication.class, webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class CacheRegressionTest {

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

    @Autowired
    private RedisConnectionFactory redisConnectionFactory;

    @Autowired
    private StringRedisTemplate redisTemplate;

    @Autowired
    private DashboardIdempotencyPort dashboardIdempotencyPort;

    @Autowired
    private MarketplaceIdempotencyPort marketplaceIdempotencyPort;

    @Test
    @Order(1)
    void realRedisHealthEndpointAndConnectionPingUp() throws Exception {
        try (RedisConnection conn = redisConnectionFactory.getConnection()) {
            assertEquals("PONG", conn.ping());
        }

        ResponseEntity<String> health = restTemplate.getForEntity("http://localhost:" + port + "/health", String.class);
        assertEquals(HttpStatus.OK, health.getStatusCode());
        JsonNode json = objectMapper.readTree(health.getBody());
        assertEquals("UP", json.get("status").asText());
        assertEquals("UP", json.get("postgres").asText());
        assertEquals("UP", json.get("redis").asText());
    }

    @Test
    @Order(2)
    void idempotencyStoresCacheHashesInRealRedisWithPositiveTtl() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String dashKey = "tenant-default:dash-reg-" + suffix;
        HitlCreditOffer offer = sampleOffer("apr-cache-" + suffix, "cust-cache-" + suffix, "Garanti BBVA");

        dashboardIdempotencyPort.saveSuccess(dashKey, "hash-dash-" + suffix, offer, Instant.now());
        String dashRedisKey = "lend:dash:idem:" + dashKey;
        assertEquals("hash-dash-" + suffix, redisTemplate.opsForValue().get(dashRedisKey));
        Long dashTtlSeconds = redisTemplate.getExpire(dashRedisKey);
        assertNotNull(dashTtlSeconds);
        assertTrue(dashTtlSeconds > 0, "Expected positive Redis TTL on dashboard idempotency key");

        String mktKey = "idem-mkt-cache-" + suffix;
        record SampleQuote(String requestId, long amountMinor) {}
        marketplaceIdempotencyPort.save(mktKey, "hash-mkt-" + suffix, new SampleQuote("req-" + suffix, 25_000L));
        String mktRedisKey = "lend:marketplace:idem:marketplace:" + mktKey;
        assertEquals("hash-mkt-" + suffix, redisTemplate.opsForValue().get(mktRedisKey));
        Optional<SampleQuote> replayed = marketplaceIdempotencyPort.findReplay(
                mktKey, "hash-mkt-" + suffix, SampleQuote.class);
        assertTrue(replayed.isPresent());
        assertEquals("req-" + suffix, replayed.get().requestId());
    }

    @Test
    @Order(3)
    void cacheInvalidationFallsBackCleanlyToPostgresRecord() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String dashKey = "tenant-default:dash-evict-" + suffix;
        HitlCreditOffer offer = sampleOffer("apr-evict-" + suffix, "cust-evict-" + suffix, "Yapi Kredi");

        dashboardIdempotencyPort.saveSuccess(dashKey, "hash-evict-" + suffix, offer, Instant.now());
        String dashRedisKey = "lend:dash:idem:" + dashKey;
        assertTrue(Boolean.TRUE.equals(redisTemplate.hasKey(dashRedisKey)));

        // Simulate cache eviction / invalidation in Redis; PostgreSQL store must preserve replay truth.
        assertTrue(Boolean.TRUE.equals(redisTemplate.delete(dashRedisKey)));
        assertTrue(Boolean.FALSE.equals(redisTemplate.hasKey(dashRedisKey)));

        Optional<DashboardIdempotencyPort.StoredDecision> recovered = dashboardIdempotencyPort.findValid(dashKey, Instant.now());
        assertTrue(recovered.isPresent());
        assertEquals("hash-evict-" + suffix, recovered.get().payloadHash());
        assertEquals(200, recovered.get().httpStatus());
    }

    @Test
    @Order(4)
    void concurrentRedisCacheReadsAndHealthChecksMeetLatencySla() {
        String prefix = "lend:reg:load:" + UUID.randomUUID().toString().substring(0, 8) + ":";
        // Warm up Lettuce connection before measuring concurrent Redis cache SLA.
        redisTemplate.opsForValue().set(prefix + "warmup", "ok", Duration.ofMinutes(1));
        assertEquals("ok", redisTemplate.opsForValue().get(prefix + "warmup"));

        List<CompletableFuture<Long>> futures = new ArrayList<>();
        long wallStart = System.nanoTime();
        for (int i = 0; i < 20; i++) {
            final int idx = i;
            futures.add(CompletableFuture.supplyAsync(() -> {
                long redisStarted = System.nanoTime();
                String key = prefix + idx;
                redisTemplate.opsForValue().set(key, "val-" + idx, Duration.ofMinutes(2));
                assertEquals("val-" + idx, redisTemplate.opsForValue().get(key));
                long redisElapsedMs = (System.nanoTime() - redisStarted) / 1_000_000L;

                ResponseEntity<String> res = restTemplate.getForEntity("http://localhost:" + port + "/health", String.class);
                assertEquals(HttpStatus.OK, res.getStatusCode());
                return redisElapsedMs;
            }));
        }

        CompletableFuture.allOf(futures.toArray(new CompletableFuture[0])).join();
        long wallElapsedMs = (System.nanoTime() - wallStart) / 1_000_000L;
        double avgRedisMs = futures.stream().mapToLong(CompletableFuture::join).average().orElse(0.0);
        assertTrue(avgRedisMs < 250.0, "Concurrent Redis set/get avg latency too high: " + avgRedisMs + "ms");
        assertTrue(wallElapsedMs < 15_000L, "20 concurrent Redis + /health calls exceeded 15s wall budget: " + wallElapsedMs + "ms");
    }

    private static HitlCreditOffer sampleOffer(String approvalId, String customerRef, String lenderName) {
        Instant now = Instant.now();
        return new HitlCreditOffer(
                "tenant-default",
                approvalId,
                "offer-" + approvalId,
                "req-" + approvalId,
                customerRef,
                lenderName,
                "TRY",
                20000.0,
                34.9,
                1850.0,
                21850.0,
                12,
                1820.83,
                true,
                false,
                "mandate-" + approvalId,
                LendRegressionContainers.TRACEPARENT,
                HitlApprovalStatus.APPROVED,
                now.plusSeconds(86400),
                now,
                "lend-operator",
                "Verified cache regression",
                List.of());
    }
}
