package com.loanmanagement.acceptance.infrastructure;

import com.loanmanagement.acceptance.application.LendEventPublisher;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

@Component
public class CloudEventsKafkaPublisher implements LendEventPublisher {

    private static final String CE_SPECVERSION = "1.0";
    private static final String CE_SOURCE = "urn:bank:svc-ln-loan-lifecycle:lend";
    private static final Pattern TRACEPARENT_PATTERN = Pattern.compile(
            "^00-(?!0{32})[0-9a-f]{32}-(?!0{16})[0-9a-f]{16}-[0-9a-f]{2}$");

    private final KafkaTemplate<String, String> kafkaTemplate;

    public CloudEventsKafkaPublisher(KafkaTemplate<String, String> kafkaTemplate) {
        this.kafkaTemplate = Objects.requireNonNull(kafkaTemplate, "kafkaTemplate must not be null");
    }

    @Override
    public String publish(
            String topic,
            String partitionKey,
            String payloadJson,
            Instant occurredAt,
            String traceparent,
            String mandateId) {
        String eventId = UUID.randomUUID().toString();
        String resolvedTrace = resolveTraceparent(traceparent);
        ProducerRecord<String, String> record = new ProducerRecord<>(topic, partitionKey, payloadJson);
        addHeader(record, "ce_id", eventId);
        addHeader(record, "ce_type", topic);
        addHeader(record, "ce_specversion", CE_SPECVERSION);
        addHeader(record, "ce_source", CE_SOURCE);
        addHeader(record, "ce_time", occurredAt.toString());
        addHeader(record, "traceparent", resolvedTrace);
        if (mandateId != null && !mandateId.isBlank()) {
            addHeader(record, "mandateid", mandateId.trim());
        }
        try {
            kafkaTemplate.send(record).get(15, TimeUnit.SECONDS);
            return eventId;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted sending CloudEvent " + topic, ex);
        } catch (Exception ex) {
            throw new IllegalStateException("Failed sending CloudEvent " + topic, ex);
        }
    }

    public static String resolveTraceparent(String traceparent) {
        if (traceparent != null) {
            String normalized = traceparent.trim().toLowerCase();
            if (TRACEPARENT_PATTERN.matcher(normalized).matches()) {
                return normalized;
            }
        }
        UUID trace = UUID.randomUUID();
        UUID span = UUID.randomUUID();
        String traceId = String.format("%016x%016x", trace.getMostSignificantBits(), trace.getLeastSignificantBits());
        if ("00000000000000000000000000000000".equals(traceId)) {
            traceId = "00000000000000000000000000000001";
        }
        long spanBits = span.getLeastSignificantBits();
        return "00-" + traceId + "-" + String.format("%016x", spanBits == 0L ? 1L : spanBits) + "-01";
    }

    private static void addHeader(ProducerRecord<String, String> record, String key, String value) {
        record.headers().add(key, value.getBytes(StandardCharsets.UTF_8));
    }
}
