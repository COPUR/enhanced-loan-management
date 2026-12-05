package com.loanmanagement.marketplace.infrastructure.adapter.outbox;

import com.loanmanagement.marketplace.application.port.MarketplaceOutboxMessage;
import com.loanmanagement.marketplace.application.port.MarketplaceOutboxPort;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Interim Kafka-backed outbox adapter that awaits broker publish confirmation within a bounded timeout.
 * In production PostgreSQL persistence deployments, replace with a DB transactional outbox table + async relay
 * so broker unavailability cannot block request transactions.
 */
@Component
public class KafkaMarketplaceOutboxAdapter implements MarketplaceOutboxPort {

    private static final Duration DEFAULT_PUBLISH_TIMEOUT = Duration.ofSeconds(5);

    private final KafkaTemplate<String, String> kafkaTemplate;
    private final Duration publishTimeout;
    private final List<MarketplaceOutboxMessage> outbox = new CopyOnWriteArrayList<>();

    @Autowired
    public KafkaMarketplaceOutboxAdapter(@Autowired(required = false) KafkaTemplate<String, String> kafkaTemplate) {
        this(kafkaTemplate, DEFAULT_PUBLISH_TIMEOUT);
    }

    public KafkaMarketplaceOutboxAdapter(
            KafkaTemplate<String, String> kafkaTemplate,
            Duration publishTimeout) {
        this.kafkaTemplate = kafkaTemplate;
        this.publishTimeout = Objects.requireNonNull(publishTimeout, "publishTimeout must not be null");
        if (publishTimeout.isZero() || publishTimeout.isNegative()) {
            throw new IllegalArgumentException("publishTimeout must be positive");
        }
    }

    @Override
    public void enqueue(MarketplaceOutboxMessage message) {
        Objects.requireNonNull(message, "message must not be null");
        if (kafkaTemplate != null) {
            ProducerRecord<String, String> record = new ProducerRecord<>(
                    message.ceType(),
                    message.partitionKey(),
                    message.payloadJson());
            addHeader(record, "ce_id", message.ceId());
            addHeader(record, "ce_type", message.ceType());
            addHeader(record, "ce_specversion", message.ceSpecVersion());
            addHeader(record, "ce_source", message.ceSource());
            addHeader(record, "ce_time", message.ceTime().toString());
            if (message.traceparent() != null && !message.traceparent().isBlank()) {
                addHeader(record, "traceparent", message.traceparent());
            }
            if (message.mandateId() != null && !message.mandateId().isBlank()) {
                addHeader(record, "mandateid", message.mandateId());
            }
            awaitBrokerConfirmation(message, kafkaTemplate.send(record));
        }
        outbox.add(message);
    }

    public List<MarketplaceOutboxMessage> snapshot() {
        return Collections.unmodifiableList(outbox);
    }

    private void awaitBrokerConfirmation(
            MarketplaceOutboxMessage message,
            CompletableFuture<SendResult<String, String>> future) {
        if (future == null) {
            throw new IllegalStateException(
                    "KafkaTemplate returned null future for outbox event " + message.ceType() + " (" + message.ceId() + ")");
        }
        try {
            future.get(publishTimeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(
                    "Interrupted awaiting Kafka confirmation for " + message.ceType() + " (" + message.ceId() + ")", ex);
        } catch (TimeoutException ex) {
            throw new IllegalStateException(
                    "Timed out awaiting Kafka confirmation for " + message.ceType() + " (" + message.ceId() + ")", ex);
        } catch (ExecutionException ex) {
            throw new IllegalStateException(
                    "Kafka publish failed for " + message.ceType() + " (" + message.ceId() + ")", ex.getCause());
        }
    }

    private static void addHeader(ProducerRecord<String, String> record, String key, String val) {
        record.headers().add(key, val.getBytes(StandardCharsets.UTF_8));
    }
}
