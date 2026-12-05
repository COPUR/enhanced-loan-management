package com.loanmanagement.dashboard.domain.port;

import com.loanmanagement.dashboard.domain.model.HitlCreditOffer;

import java.time.Instant;
import java.util.Optional;

public interface DashboardIdempotencyPort {

    record StoredDecision(
            String payloadHash,
            int httpStatus,
            HitlCreditOffer result,
            String errorCode,
            String errorDetail,
            Instant storedAtUtc
    ) {
        public boolean isSuccess() {
            return httpStatus >= 200 && httpStatus < 300 && result != null;
        }
    }

    Optional<StoredDecision> findValid(String scopedIdempotencyKey, Instant now);

    void saveSuccess(String scopedIdempotencyKey, String payloadHash, HitlCreditOffer result, Instant now);

    void saveFailure(
            String scopedIdempotencyKey,
            String payloadHash,
            int httpStatus,
            String errorCode,
            String errorDetail,
            Instant now);
}
