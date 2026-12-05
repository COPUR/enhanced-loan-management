package com.loanmanagement.bnpl.infrastructure.adapter.outbox;

import com.loanmanagement.bnpl.application.port.BnplOutboxMessage;
import com.loanmanagement.bnpl.application.port.BnplOutboxPort;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

@Component
public class KafkaBnplOutboxAdapter implements BnplOutboxPort {

    private final KafkaTemplate<String, String> kafkaTemplate;
    private final List<BnplOutboxMessage> outbox = new CopyOnWriteArrayList<>();

    public KafkaBnplOutboxAdapter(@Autowired(required = false) KafkaTemplate<String, String> kafkaTemplate) {
        this.kafkaTemplate = kafkaTemplate;
    }

    @Override
    public void enqueue(BnplOutboxMessage message) {
        outbox.add(message);
        if (kafkaTemplate == null) {
            return;
        }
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
        kafkaTemplate.send(record);
    }

    public List<BnplOutboxMessage> snapshot() {
        return Collections.unmodifiableList(outbox);
    }

    private static void addHeader(ProducerRecord<String, String> record, String key, String val) {
        record.headers().add(key, val.getBytes(StandardCharsets.UTF_8));
    }
}
