package com.loanmanagement.dashboard.domain.port;

import com.loanmanagement.dashboard.domain.model.HitlCreditOffer;

import java.time.Instant;
import java.util.Optional;

public interface DashboardIdempotencyPort {

    record StoredDecision(String payloadHash, HitlCreditOffer result, Instant storedAtUtc) {
    }

    Optional<StoredDecision> findValid(String idempotencyKey, Instant now);

    void save(String idempotencyKey, String payloadHash, HitlCreditOffer result, Instant now);
}
