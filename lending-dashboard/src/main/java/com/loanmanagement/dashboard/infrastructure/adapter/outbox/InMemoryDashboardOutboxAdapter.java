package com.loanmanagement.dashboard.infrastructure.adapter.outbox;

import com.loanmanagement.dashboard.domain.model.AuthenticatedCaller;
import com.loanmanagement.dashboard.domain.port.DashboardOutboxPort;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Component
public class InMemoryDashboardOutboxAdapter implements DashboardOutboxPort {

    private final List<OutboxRecord> records = new ArrayList<>();

    public InMemoryDashboardOutboxAdapter() {
        // Seed baseline dry-run outbox events (pending relay, 0 DLQ)
        records.add(new OutboxRecord(
                "evt-seed-001",
                "evt.lend.hitl.offer.queued.v1",
                "urn:copur:lend:lending-dashboard",
                Instant.parse("2026-12-05T07:50:00Z"),
                "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01",
                AuthenticatedCaller.DEFAULT_TENANT,
                "apr_501",
                "{\"approvalId\":\"apr_501\",\"status\":\"AWAIT_HUMAN\"}",
                false));
        records.add(new OutboxRecord(
                "evt-seed-002",
                "evt.lend.hitl.offer.queued.v1",
                "urn:copur:lend:lending-dashboard",
                Instant.parse("2026-12-05T07:55:00Z"),
                "00-7cf92f3577b34da6a3ce929d0e0e4999-11f067aa0ba903a1-01",
                AuthenticatedCaller.DEFAULT_TENANT,
                "apr_502",
                "{\"approvalId\":\"apr_502\",\"status\":\"AWAIT_HUMAN\"}",
                false));
    }

    @Override
    public synchronized void publish(OutboxRecord record) {
        records.add(record);
    }

    @Override
    public synchronized List<OutboxRecord> findByTenant(String tenantId) {
        return records.stream()
                .filter(r -> r.tenantId().equals(tenantId))
                .toList();
    }

    @Override
    public synchronized int countPending(String tenantId) {
        return (int) records.stream()
                .filter(r -> r.tenantId().equals(tenantId) && !r.deadLettered())
                .count();
    }

    @Override
    public synchronized int countDeadLettered(String tenantId) {
        return (int) records.stream()
                .filter(r -> r.tenantId().equals(tenantId) && r.deadLettered())
                .count();
    }

    public static Map<String, String> toCloudEventsHeaders(OutboxRecord record) {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("ce_specversion", "1.0");
        headers.put("ce_id", record.eventId());
        headers.put("ce_type", record.eventType());
        headers.put("ce_source", record.source());
        headers.put("ce_time", record.occurredAtUtc().toString());
        headers.put("traceparent", record.traceparent());
        return headers;
    }
}
