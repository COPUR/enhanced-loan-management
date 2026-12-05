package com.loanmanagement.bnpl.infrastructure.adapter.outbox;

import com.loanmanagement.bnpl.application.port.BnplOutboxMessage;
import com.loanmanagement.bnpl.application.port.BnplOutboxPort;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;

@Component
public class KafkaBnplOutboxAdapter implements BnplOutboxPort {

    private static final Logger log = LoggerFactory.getLogger(KafkaBnplOutboxAdapter.class);

    private final KafkaTemplate<String, String> kafkaTemplate;
    private final List<BnplOutboxMessage> outbox = new CopyOnWriteArrayList<>();
    private final Queue<BnplOutboxMessage> pending = new ConcurrentLinkedQueue<>();

    public KafkaBnplOutboxAdapter(@Autowired(required = false) KafkaTemplate<String, String> kafkaTemplate) {
        this.kafkaTemplate = kafkaTemplate;
    }

    @Override
    public void enqueue(BnplOutboxMessage message) {
        Objects.requireNonNull(message, "message must not be null");
        outbox.add(message);
        pending.add(message);
    }

    @Override
    public synchronized void relayPending() {
        if (kafkaTemplate == null) {
            return;
        }
        BnplOutboxMessage message;
        while ((message = pending.peek()) != null) {
            BnplOutboxMessage current = message;
            try {
                CompletableFuture<?> future = kafkaTemplate.send(toProducerRecord(current));
                pending.poll();
                if (future != null) {
                    future.whenComplete((ignored, ex) -> {
                        if (ex != null) {
                            log.warn("Async Kafka relay failed for ceId={} ceType={}; re-queueing outbox record",
                                    current.ceId(), current.ceType(), ex);
                            pending.offer(current);
                        }
                    });
                }
            } catch (RuntimeException ex) {
                log.warn("Kafka relay failed for ceId={} ceType={}; keeping record in pending outbox",
                        current.ceId(), current.ceType(), ex);
                break;
            }
        }
    }

    public static ProducerRecord<String, String> toProducerRecord(BnplOutboxMessage message) {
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
        return record;
    }

    public List<BnplOutboxMessage> snapshot() {
        return Collections.unmodifiableList(outbox);
    }

    public List<BnplOutboxMessage> pendingSnapshot() {
        return List.copyOf(pending);
    }

    private static void addHeader(ProducerRecord<String, String> record, String key, String val) {
        record.headers().add(key, val.getBytes(StandardCharsets.UTF_8));
    }
}
