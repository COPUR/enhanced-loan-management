package com.loanmanagement.runtime.persistence;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.loanmanagement.dashboard.domain.model.HitlCreditOffer;
import com.loanmanagement.dashboard.domain.port.DashboardIdempotencyPort;
import org.springframework.context.annotation.DependsOn;
import org.springframework.context.annotation.Primary;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

@Component
@Primary
@DependsOn("lendRuntimeSchemaInitializer")
public class PostgresDashboardIdempotencyStore implements DashboardIdempotencyPort {

    private static final Duration TTL = Duration.ofHours(24);
    private static final String REDIS_PREFIX = "lend:dash:idem:";

    private final JdbcTemplate jdbcTemplate;
    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;

    public PostgresDashboardIdempotencyStore(
            JdbcTemplate jdbcTemplate,
            StringRedisTemplate redisTemplate,
            ObjectMapper objectMapper) {
        this.jdbcTemplate = jdbcTemplate;
        this.redisTemplate = redisTemplate;
        this.objectMapper = objectMapper;
    }

    @Override
    public Optional<StoredDecision> findValid(String scopedIdempotencyKey, Instant now) {
        List<StoredDecision> found = jdbcTemplate.query(
                "SELECT * FROM lend_dashboard_idempotency WHERE scoped_key = ?",
                (rs, rowNum) -> mapRow(rs),
                scopedIdempotencyKey);
        if (found.isEmpty()) {
            return Optional.empty();
        }
        StoredDecision record = found.get(0);
        if (record.storedAtUtc().plus(TTL).isBefore(now)) {
            jdbcTemplate.update("DELETE FROM lend_dashboard_idempotency WHERE scoped_key = ?", scopedIdempotencyKey);
            return Optional.empty();
        }
        return Optional.of(record);
    }

    @Override
    public void saveSuccess(String scopedIdempotencyKey, String payloadHash, HitlCreditOffer result, Instant now) {
        String offerJson = serialize(result);
        upsert(scopedIdempotencyKey, payloadHash, 200, offerJson, null, null, now);
        cacheInRedis(scopedIdempotencyKey, payloadHash);
    }

    @Override
    public void saveFailure(
            String scopedIdempotencyKey,
            String payloadHash,
            int httpStatus,
            String errorCode,
            String errorDetail,
            Instant now) {
        upsert(scopedIdempotencyKey, payloadHash, httpStatus, null, errorCode, errorDetail, now);
        cacheInRedis(scopedIdempotencyKey, payloadHash);
    }

    private void upsert(
            String scopedKey,
            String payloadHash,
            int httpStatus,
            String offerJson,
            String errorCode,
            String errorDetail,
            Instant now) {
        int updated = jdbcTemplate.update("""
                UPDATE lend_dashboard_idempotency
                SET payload_hash = ?, http_status = ?, offer_json = ?, error_code = ?, error_detail = ?, stored_at = ?
                WHERE scoped_key = ?
                """, payloadHash, httpStatus, offerJson, errorCode, errorDetail, Timestamp.from(now), scopedKey);
        if (updated == 0) {
            String onConflict = SqlConflictSupport.isPostgreSql(jdbcTemplate) ? " ON CONFLICT (scoped_key) DO NOTHING" : "";
            jdbcTemplate.update("""
                    INSERT INTO lend_dashboard_idempotency (
                        scoped_key, payload_hash, http_status, offer_json, error_code, error_detail, stored_at
                    ) VALUES (?, ?, ?, ?, ?, ?, ?)
                    """ + onConflict, scopedKey, payloadHash, httpStatus, offerJson, errorCode, errorDetail, Timestamp.from(now));
        }
    }

    private void cacheInRedis(String scopedKey, String payloadHash) {
        try {
            redisTemplate.opsForValue().set(REDIS_PREFIX + scopedKey, payloadHash, TTL);
        } catch (Exception ignored) {
            // PostgreSQL durability remains authoritative if Redis cache write is transient
        }
    }

    private StoredDecision mapRow(java.sql.ResultSet rs) throws java.sql.SQLException {
        String offerJson = rs.getString("offer_json");
        HitlCreditOffer offer = null;
        if (offerJson != null && !offerJson.isBlank()) {
            try {
                offer = objectMapper.readValue(offerJson, HitlCreditOffer.class);
            } catch (Exception ex) {
                throw new IllegalStateException("Unable to deserialize cached HITL offer", ex);
            }
        }
        return new StoredDecision(
                rs.getString("payload_hash"),
                rs.getInt("http_status"),
                offer,
                rs.getString("error_code"),
                rs.getString("error_detail"),
                rs.getTimestamp("stored_at").toInstant());
    }

    private String serialize(HitlCreditOffer result) {
        try {
            return objectMapper.writeValueAsString(result);
        } catch (Exception ex) {
            throw new IllegalStateException("Unable to serialize HITL offer", ex);
        }
    }
}
