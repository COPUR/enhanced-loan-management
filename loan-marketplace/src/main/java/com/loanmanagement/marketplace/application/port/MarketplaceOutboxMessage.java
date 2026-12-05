package com.loanmanagement.marketplace.application.port;

import java.time.Instant;
import java.util.Objects;

public record MarketplaceOutboxMessage(
        String ceId,
        String ceType,
        String ceSpecVersion,
        String ceSource,
        Instant ceTime,
        String traceparent,
        String mandateId,
        String partitionKey,
        String payloadJson
) {

    public MarketplaceOutboxMessage {
        Objects.requireNonNull(ceId, "ceId must not be null");
        Objects.requireNonNull(ceType, "ceType must not be null");
        Objects.requireNonNull(ceSpecVersion, "ceSpecVersion must not be null");
        Objects.requireNonNull(ceSource, "ceSource must not be null");
        Objects.requireNonNull(ceTime, "ceTime must not be null");
        Objects.requireNonNull(partitionKey, "partitionKey must not be null");
        Objects.requireNonNull(payloadJson, "payloadJson must not be null");
    }
}
