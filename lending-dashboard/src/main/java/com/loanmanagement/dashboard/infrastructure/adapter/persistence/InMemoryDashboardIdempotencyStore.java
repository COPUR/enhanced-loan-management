package com.loanmanagement.dashboard.infrastructure.adapter.persistence;

import com.loanmanagement.dashboard.domain.model.HitlCreditOffer;
import com.loanmanagement.dashboard.domain.port.DashboardIdempotencyPort;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

@Component
public class InMemoryDashboardIdempotencyStore implements DashboardIdempotencyPort {

    private static final Duration RETENTION_TTL = Duration.ofHours(24);

    private final Map<String, StoredDecision> store = new ConcurrentHashMap<>();

    @Override
    public Optional<StoredDecision> findValid(String idempotencyKey, Instant now) {
        evictExpired(now);
        StoredDecision stored = store.get(idempotencyKey);
        if (stored == null || isExpired(stored, now)) {
            return Optional.empty();
        }
        return Optional.of(stored);
    }

    @Override
    public void save(String idempotencyKey, String payloadHash, HitlCreditOffer result, Instant now) {
        evictExpired(now);
        store.put(idempotencyKey, new StoredDecision(payloadHash, result, now));
    }

    private void evictExpired(Instant now) {
        store.entrySet().removeIf(entry -> isExpired(entry.getValue(), now));
    }

    private static boolean isExpired(StoredDecision stored, Instant now) {
        return stored.storedAtUtc().plus(RETENTION_TTL).isBefore(now);
    }
}
