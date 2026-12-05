package com.loanmanagement.acceptance.application;

import java.time.Instant;

public interface LendEventPublisher {

    String publish(
            String topic,
            String partitionKey,
            String payloadJson,
            Instant occurredAt,
            String traceparent,
            String mandateId);
}
