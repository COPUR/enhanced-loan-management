package com.loanmanagement.runtime.bnpl;

import com.loanmanagement.bnpl.application.port.BnplOutboxMessage;
import com.loanmanagement.bnpl.application.port.BnplOutboxPort;
import com.loanmanagement.dashboard.domain.model.AuthenticatedCaller;
import com.loanmanagement.runtime.config.LendingRuntimeProperties;
import com.loanmanagement.runtime.persistence.SqlConflictSupport;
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
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;

@Component
@Primary
@DependsOn("lendRuntimeSchemaInitializer")
public class PostgresBnplOutboxAdapter implements BnplOutboxPort {

    private static final Logger log = LoggerFactory.getLogger(PostgresBnplOutboxAdapter.class);

    private final JdbcTemplate jdbcTemplate;
    private final KafkaTemplate<String, String> kafkaTemplate;
    private final LendingRuntimeProperties properties;
    private final Queue<BnplOutboxMessage> pending = new ConcurrentLinkedQueue<>();

    public PostgresBnplOutboxAdapter(
            JdbcTemplate jdbcTemplate,
            KafkaTemplate<String, String> kafkaTemplate,
            LendingRuntimeProperties properties) {
        this.jdbcTemplate = jdbcTemplate;
        this.kafkaTemplate = kafkaTemplate;
        this.properties = properties;
    }

    @Override
    public void enqueue(BnplOutboxMessage message) {
        String onConflict = SqlConflictSupport.isPostgreSql(jdbcTemplate) ? " ON CONFLICT (event_id) DO NOTHING" : "";
        jdbcTemplate.update("""
                INSERT INTO lend_outbox_events (
                    event_id, tenant_id, event_type, source, occurred_at, traceparent,
                    aggregate_id, payload_json, dead_lettered
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                """ + onConflict,
                message.ceId(),
                AuthenticatedCaller.DEFAULT_TENANT,
                message.ceType(),
                message.ceSource(),
                Timestamp.from(message.ceTime()),
                message.traceparent(),
                message.partitionKey(),
                message.payloadJson(),
                false);
        pending.add(message);
    }

    @Override
    public synchronized void relayPending() {
        if (kafkaTemplate == null) {
            return;
        }
        BnplOutboxMessage msg;
        while ((msg = pending.poll()) != null) {
            final BnplOutboxMessage current = msg;
            try {
                ProducerRecord<String, String> record = new ProducerRecord<>(
                        properties.getKafkaTopic(), current.partitionKey(), current.payloadJson());
                record.headers().add(new RecordHeader("ce_id", current.ceId().getBytes(StandardCharsets.UTF_8)));
                record.headers().add(new RecordHeader("ce_type", current.ceType().getBytes(StandardCharsets.UTF_8)));
                record.headers().add(new RecordHeader("ce_specversion", current.ceSpecVersion().getBytes(StandardCharsets.UTF_8)));
                record.headers().add(new RecordHeader("ce_source", current.ceSource().getBytes(StandardCharsets.UTF_8)));
                record.headers().add(new RecordHeader("ce_time", current.ceTime().toString().getBytes(StandardCharsets.UTF_8)));
                record.headers().add(new RecordHeader("ce_subject", current.partitionKey().getBytes(StandardCharsets.UTF_8)));
                record.headers().add(new RecordHeader("ce_datacontenttype", "application/json".getBytes(StandardCharsets.UTF_8)));
                record.headers().add(new RecordHeader("traceparent", current.traceparent().getBytes(StandardCharsets.UTF_8)));
                if (current.mandateId() != null && !current.mandateId().isBlank()) {
                    record.headers().add(new RecordHeader("mandateid", current.mandateId().getBytes(StandardCharsets.UTF_8)));
                }
                var future = kafkaTemplate.send(record);
                if (future != null) {
                    future.whenComplete((ignored, ex) -> {
                        if (ex != null) {
                            log.warn("Async Kafka relay failed for eventId={} ceType={}", current.ceId(), current.ceType(), ex);
                        } else {
                            jdbcTemplate.update(
                                    "UPDATE lend_outbox_events SET published_at = ? WHERE event_id = ?",
                                    Timestamp.from(Instant.now()), current.ceId());
                        }
                    });
                }
            } catch (RuntimeException ex) {
                log.warn("Kafka relay failed for eventId={} ceType={}; durable in postgres outbox", current.ceId(), current.ceType(), ex);
            }
        }
    }
}
