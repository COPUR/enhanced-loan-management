package com.loanmanagement.runtime.persistence;

import com.loanmanagement.dashboard.domain.port.DashboardOutboxPort;
import com.loanmanagement.runtime.config.LendingRuntimeProperties;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.header.internals.RecordHeader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.DependsOn;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;

@Component
@Primary
@DependsOn("lendRuntimeSchemaInitializer")
public class PostgresDashboardOutboxAdapter implements DashboardOutboxPort {

    private static final Logger log = LoggerFactory.getLogger(PostgresDashboardOutboxAdapter.class);

    private final JdbcTemplate jdbcTemplate;
    private final KafkaTemplate<String, String> kafkaTemplate;
    private final LendingRuntimeProperties properties;

    public PostgresDashboardOutboxAdapter(
            JdbcTemplate jdbcTemplate,
            KafkaTemplate<String, String> kafkaTemplate,
            LendingRuntimeProperties properties) {
        this.jdbcTemplate = jdbcTemplate;
        this.kafkaTemplate = kafkaTemplate;
        this.properties = properties;
    }

    @Override
    public void publish(OutboxRecord record) {
        jdbcTemplate.update("""
                INSERT INTO lend_outbox_events (
                    event_id, tenant_id, event_type, source, occurred_at, traceparent,
                    aggregate_id, payload_json, dead_lettered
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                record.eventId(), record.tenantId(), record.eventType(), record.source(),
                Timestamp.from(record.occurredAtUtc()), record.traceparent(),
                record.aggregateId(), record.payloadJson(), record.deadLettered());

        try {
            ProducerRecord<String, String> kafkaRecord = new ProducerRecord<>(
                    properties.getKafkaTopic(), record.aggregateId(), record.payloadJson());
            kafkaRecord.headers().add(new RecordHeader("ce_id", record.eventId().getBytes(StandardCharsets.UTF_8)));
            kafkaRecord.headers().add(new RecordHeader("ce_type", record.eventType().getBytes(StandardCharsets.UTF_8)));
            kafkaRecord.headers().add(new RecordHeader("ce_specversion", "1.0".getBytes(StandardCharsets.UTF_8)));
            kafkaRecord.headers().add(new RecordHeader("ce_source", record.source().getBytes(StandardCharsets.UTF_8)));
            kafkaRecord.headers().add(new RecordHeader("ce_time", record.occurredAtUtc().toString().getBytes(StandardCharsets.UTF_8)));
            kafkaRecord.headers().add(new RecordHeader("ce_subject", record.aggregateId().getBytes(StandardCharsets.UTF_8)));
            kafkaRecord.headers().add(new RecordHeader("ce_datacontenttype", "application/json".getBytes(StandardCharsets.UTF_8)));
            kafkaRecord.headers().add(new RecordHeader("traceparent", record.traceparent().getBytes(StandardCharsets.UTF_8)));
            var future = kafkaTemplate.send(kafkaRecord);
            if (future != null) {
                future.whenComplete((ignored, ex) -> {
                    if (ex != null) {
                        log.warn("Async Kafka publish failed for eventId={} ceType={}", record.eventId(), record.eventType(), ex);
                    } else {
                        jdbcTemplate.update(
                                "UPDATE lend_outbox_events SET published_at = ? WHERE event_id = ?",
                                Timestamp.from(Instant.now()), record.eventId());
                    }
                });
            }
        } catch (Exception ex) {
            log.warn("Kafka publish failed for eventId={} ceType={}; durable in postgres outbox", record.eventId(), record.eventType(), ex);
        }
    }

    @Override
    public List<OutboxRecord> findByTenant(String tenantId) {
        return jdbcTemplate.query(
                "SELECT * FROM lend_outbox_events WHERE tenant_id = ? ORDER BY occurred_at",
                (rs, rowNum) -> new OutboxRecord(
                        rs.getString("event_id"),
                        rs.getString("event_type"),
                        rs.getString("source"),
                        rs.getTimestamp("occurred_at").toInstant(),
                        rs.getString("traceparent"),
                        rs.getString("tenant_id"),
                        rs.getString("aggregate_id"),
                        rs.getString("payload_json"),
                        rs.getBoolean("dead_lettered")),
                tenantId);
    }

    @Override
    public int countPending(String tenantId) {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM lend_outbox_events WHERE tenant_id = ? AND dead_lettered = false",
                Integer.class, tenantId);
        return count != null ? count : 0;
    }

    @Override
    public int countDeadLettered(String tenantId) {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM lend_outbox_events WHERE tenant_id = ? AND dead_lettered = true",
                Integer.class, tenantId);
        return count != null ? count : 0;
    }
}
