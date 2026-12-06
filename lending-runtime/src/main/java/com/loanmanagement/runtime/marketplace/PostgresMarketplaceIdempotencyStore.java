package com.loanmanagement.runtime.marketplace;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.loanmanagement.dashboard.domain.model.AuthenticatedCaller;
import com.loanmanagement.marketplace.application.exception.IdempotencyConflictException;
import com.loanmanagement.marketplace.application.port.MarketplaceIdempotencyPort;
import com.loanmanagement.runtime.persistence.SqlConflictSupport;
import org.springframework.context.annotation.DependsOn;
import org.springframework.context.annotation.Primary;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;

@Component
@Primary
@DependsOn("lendRuntimeSchemaInitializer")
public class PostgresMarketplaceIdempotencyStore implements MarketplaceIdempotencyPort {

    private static final Duration TTL = Duration.ofHours(24);
    private static final String REDIS_PREFIX = "lend:marketplace:idem:";

    private final JdbcTemplate jdbcTemplate;
    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;

    public PostgresMarketplaceIdempotencyStore(
            JdbcTemplate jdbcTemplate,
            StringRedisTemplate redisTemplate,
            ObjectMapper objectMapper) {
        this.jdbcTemplate = jdbcTemplate;
        this.redisTemplate = redisTemplate;
        this.objectMapper = objectMapper;
    }

    @Override
    public <T> Optional<T> findReplay(String key, String requestHash, Class<T> responseType) {
        String scoped = "marketplace:" + key;
        List<String[]> rows = jdbcTemplate.query(
                "SELECT payload_hash, response_json, expires_at FROM lend_idempotency WHERE idem_key = ?",
                (rs, rowNum) -> {
                    Timestamp exp = rs.getTimestamp("expires_at");
                    return new String[]{
                            rs.getString("payload_hash"),
                            rs.getString("response_json"),
                            exp != null ? exp.toInstant().toString() : null
                    };
                },
                scoped);
        if (rows.isEmpty()) {
            return Optional.empty();
        }
        String[] row = rows.getFirst();
        if (row[2] != null && Instant.parse(row[2]).isBefore(Instant.now())) {
            jdbcTemplate.update("DELETE FROM lend_idempotency WHERE idem_key = ?", scoped);
            return Optional.empty();
        }
        if (!row[0].equals(requestHash)) {
            throw new IdempotencyConflictException("Idempotency-Key reused with mismatched payload: " + key);
        }
        try {
            return Optional.of(objectMapper.readValue(row[1], responseType));
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to deserialize marketplace idempotency response", ex);
        }
    }

    @Override
    public void save(String key, String requestHash, Object response) {
        String scoped = "marketplace:" + key;
        try {
            String json = objectMapper.writeValueAsString(response);
            Instant now = Instant.now();
            String onConflict = SqlConflictSupport.isPostgreSql(jdbcTemplate) ? " ON CONFLICT (idem_key) DO NOTHING" : "";
            jdbcTemplate.update("""
                    INSERT INTO lend_idempotency (idem_key, tenant_id, payload_hash, response_json, created_at, expires_at)
                    VALUES (?, ?, ?, ?, ?, ?)
                    """ + onConflict,
                    scoped,
                    AuthenticatedCaller.DEFAULT_TENANT,
                    requestHash,
                    json,
                    Timestamp.from(now),
                    Timestamp.from(now.plus(TTL)));
            try {
                redisTemplate.opsForValue().set(REDIS_PREFIX + scoped, requestHash, TTL);
            } catch (Exception ignored) {
                // Postgres remains authoritative
            }
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to persist marketplace idempotency record", ex);
        }
    }

    @Override
    public String hashPayload(String canonicalPayload) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(canonicalPayload.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }
}
