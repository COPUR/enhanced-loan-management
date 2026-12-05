package com.loanmanagement.bnpl.application.port;

import java.time.Instant;
import java.util.Objects;
import java.util.regex.Pattern;

public record BnplOutboxMessage(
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

    public static final Pattern TRACEPARENT_PATTERN =
            Pattern.compile("^00-(?!0{32})[0-9a-f]{32}-(?!0{16})[0-9a-f]{16}-[0-9a-f]{2}$");

    public BnplOutboxMessage {
        Objects.requireNonNull(ceId, "ceId must not be null");
        Objects.requireNonNull(ceType, "ceType must not be null");
        Objects.requireNonNull(ceSpecVersion, "ceSpecVersion must not be null");
        Objects.requireNonNull(ceSource, "ceSource must not be null");
        Objects.requireNonNull(ceTime, "ceTime must not be null");
        if (traceparent == null || !TRACEPARENT_PATTERN.matcher(traceparent).matches()) {
            throw new IllegalArgumentException("Invalid non-zero W3C traceparent: " + traceparent);
        }
        Objects.requireNonNull(partitionKey, "partitionKey must not be null");
        Objects.requireNonNull(payloadJson, "payloadJson must not be null");
    }
}
