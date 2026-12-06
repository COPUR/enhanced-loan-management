package com.loanmanagement.runtime.marketplace;

import com.loanmanagement.dashboard.domain.model.AuthenticatedCaller;
import com.loanmanagement.marketplace.application.port.MarketplaceOutboxMessage;
import com.loanmanagement.marketplace.application.port.MarketplaceOutboxPort;
import com.loanmanagement.runtime.config.LendingRuntimeProperties;
import com.loanmanagement.runtime.persistence.SqlConflictSupport;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.header.internals.RecordHeader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.DependsOn;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;

@Component
@Primary
@DependsOn("lendRuntimeSchemaInitializer")
public class PostgresMarketplaceOutboxAdapter implements MarketplaceOutboxPort {

    private static final Logger log = LoggerFactory.getLogger(PostgresMarketplaceOutboxAdapter.class);

    private final JdbcTemplate jdbcTemplate;
    private final KafkaTemplate<String, String> kafkaTemplate;
    private final LendingRuntimeProperties properties;

    public PostgresMarketplaceOutboxAdapter(
            JdbcTemplate jdbcTemplate,
            @Autowired(required = false) KafkaTemplate<String, String> kafkaTemplate,
            LendingRuntimeProperties properties) {
        this.jdbcTemplate = jdbcTemplate;
        this.kafkaTemplate = kafkaTemplate;
        this.properties = properties;
    }

    @Override
    public void enqueue(MarketplaceOutboxMessage message) {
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
                message.traceparent() != null && !message.traceparent().isBlank() ? message.traceparent() : "",
                message.partitionKey(),
                message.payloadJson(),
                false);
        if (kafkaTemplate == null) {
            return;
        }
        try {
            ProducerRecord<String, String> record = new ProducerRecord<>(
                    properties.getKafkaTopic(), message.partitionKey(), message.payloadJson());
            addHeader(record, "ce_id", message.ceId());
            addHeader(record, "ce_type", message.ceType());
            addHeader(record, "ce_specversion", message.ceSpecVersion());
            addHeader(record, "ce_source", message.ceSource());
            addHeader(record, "ce_time", message.ceTime().toString());
            addHeader(record, "ce_subject", message.partitionKey());
            addHeader(record, "ce_datacontenttype", "application/json");
            if (message.traceparent() != null && !message.traceparent().isBlank()) {
                addHeader(record, "traceparent", message.traceparent());
            }
            if (message.mandateId() != null && !message.mandateId().isBlank()) {
                addHeader(record, "mandateid", message.mandateId());
            }
            var future = kafkaTemplate.send(record);
            if (future != null) {
                future.whenComplete((ignored, ex) -> {
                    if (ex != null) {
                        log.warn("Async Kafka relay failed for eventId={} ceType={}", message.ceId(), message.ceType(), ex);
                    } else {
                        jdbcTemplate.update(
                                "UPDATE lend_outbox_events SET published_at = ? WHERE event_id = ?",
                                Timestamp.from(Instant.now()),
                                message.ceId());
                    }
                });
            }
        } catch (RuntimeException ex) {
            log.warn("Kafka relay unavailable for marketplace eventId={} ceType={}", message.ceId(), message.ceType(), ex);
        }
    }

    private static void addHeader(ProducerRecord<String, String> record, String key, String value) {
        record.headers().add(new RecordHeader(key, value.getBytes(StandardCharsets.UTF_8)));
    }
}
