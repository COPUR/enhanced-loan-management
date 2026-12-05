package com.loanmanagement.dashboard.domain.port;

import java.time.Instant;
import java.util.List;
import java.util.Objects;

public interface DashboardOutboxPort {

    record OutboxRecord(
            String eventId,
            String eventType,
            String source,
            Instant occurredAtUtc,
            String traceparent,
            String tenantId,
            String aggregateId,
            String payloadJson,
            boolean deadLettered
    ) {
        public OutboxRecord {
            Objects.requireNonNull(eventId, "eventId must not be null");
            Objects.requireNonNull(eventType, "eventType must not be null");
            Objects.requireNonNull(source, "source must not be null");
            Objects.requireNonNull(occurredAtUtc, "occurredAtUtc must not be null");
            Objects.requireNonNull(traceparent, "traceparent must not be null");
            Objects.requireNonNull(tenantId, "tenantId must not be null");
            Objects.requireNonNull(aggregateId, "aggregateId must not be null");
            Objects.requireNonNull(payloadJson, "payloadJson must not be null");
        }
    }

    void publish(OutboxRecord record);

    List<OutboxRecord> findByTenant(String tenantId);

    int countPending(String tenantId);

    int countDeadLettered(String tenantId);
}
