package com.loanmanagement.acceptance.support;

import org.apache.kafka.clients.admin.AdminClient;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.header.Header;
import org.apache.kafka.common.serialization.StringDeserializer;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

public final class KafkaEventProbe implements AutoCloseable {

    private static final Pattern W3C_TRACEPARENT_PATTERN = Pattern.compile(
            "^00-(?!0{32})[0-9a-f]{32}-(?!0{16})[0-9a-f]{16}-[0-9a-f]{2}$");

    public static final List<String> ALL_LEND_TOPICS = List.of(
            "evt.acc.account.v1",
            "evt.wallet.topped-up.v1",
            "evt.wallet.debited.v1",
            "evt.wallet.refunded.v1",
            "evt.wallet.credited.v1",
            "wallet.credit.failed.v1",
            "evt.ln.offer.received.v1",
            "evt.ln.offer.expired.v1",
            "evt.ln.loan.disbursed.v1",
            "evt.ln.loan.disbursement-compensated.v1",
            "evt.ln.pre-contract-disclosed.v1",
            "evt.ln.loan.fully-paid.v1",
            "evt.bnpl.limit.assigned.v1",
            "evt.bnpl.purchase.created.v1",
            "evt.bnpl.instalment.collected.v1",
            "evt.bnpl.instalment.failed.v1"
    );

    private final KafkaConsumer<String, String> consumer;
    private final List<TopicPartition> partitions;
    private final List<ConsumerRecord<String, String>> scenarioRecords = new ArrayList<>();

    public KafkaEventProbe(String bootstrapServers) {
        ensureTopicsExist(bootstrapServers);
        Properties props = new Properties();
        props.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers);
        props.put(ConsumerConfig.GROUP_ID_CONFIG, "lend-acceptance-probe-" + UUID.randomUUID());
        props.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        props.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        props.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "latest");
        props.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, "false");
        this.consumer = new KafkaConsumer<>(props);
        this.partitions = ALL_LEND_TOPICS.stream()
                .map(topic -> new TopicPartition(topic, 0))
                .toList();
        this.consumer.assign(partitions);
    }

    public synchronized void resetCursorToEnd() {
        scenarioRecords.clear();
        Map<TopicPartition, Long> endOffsets = consumer.endOffsets(partitions);
        for (TopicPartition tp : partitions) {
            consumer.seek(tp, endOffsets.getOrDefault(tp, 0L));
        }
    }

    public synchronized void drainNow() {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(400);
        while (System.nanoTime() < deadline) {
            ConsumerRecords<String, String> records = consumer.poll(Duration.ofMillis(80));
            if (records.isEmpty()) {
                break;
            }
            for (ConsumerRecord<String, String> rec : records) {
                scenarioRecords.add(rec);
            }
        }
    }

    public synchronized List<ConsumerRecord<String, String>> awaitTopic(String topic, Duration timeout) {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            ConsumerRecords<String, String> polled = consumer.poll(Duration.ofMillis(100));
            for (ConsumerRecord<String, String> rec : polled) {
                scenarioRecords.add(rec);
            }
            List<ConsumerRecord<String, String>> matched = scenarioRecords.stream()
                    .filter(r -> topic.equals(r.topic()))
                    .toList();
            if (!matched.isEmpty()) {
                return matched;
            }
        }
        return Collections.emptyList();
    }

    public synchronized List<ConsumerRecord<String, String>> allForScenario(Duration settleWindow) {
        long deadline = System.nanoTime() + settleWindow.toNanos();
        while (System.nanoTime() < deadline) {
            ConsumerRecords<String, String> polled = consumer.poll(Duration.ofMillis(80));
            for (ConsumerRecord<String, String> rec : polled) {
                scenarioRecords.add(rec);
            }
        }
        return List.copyOf(scenarioRecords);
    }

    public static void assertCloudEventsHeaders(ConsumerRecord<String, String> record, String expectedType) {
        String ceId = headerValue(record, "ce_id");
        String ceType = headerValue(record, "ce_type");
        String ceSpecVersion = headerValue(record, "ce_specversion");
        String ceSource = headerValue(record, "ce_source");
        String ceTime = headerValue(record, "ce_time");
        String traceparent = headerValue(record, "traceparent");
        String mandateId = headerValue(record, "mandateid");

        assertThat(ceId).as("ce_id on %s", record.topic()).isNotBlank();
        assertThat(ceType).as("ce_type on %s", record.topic()).isEqualTo(expectedType);
        assertThat(ceSpecVersion).as("ce_specversion on %s", record.topic()).isEqualTo("1.0");
        assertThat(ceSource).as("ce_source on %s", record.topic()).isNotBlank();
        assertThat(Instant.parse(ceTime)).as("ce_time on %s", record.topic()).isNotNull();
        assertThat(traceparent).as("traceparent on %s", record.topic()).matches(W3C_TRACEPARENT_PATTERN);
        if (!"evt.ln.offer.expired.v1".equals(expectedType)) {
            assertThat(mandateId).as("mandateid on %s", record.topic()).isNotBlank();
        } else if (mandateId != null) {
            assertThat(mandateId).as("mandateid on %s", record.topic()).isNotBlank();
        }
    }

    public static String headerValue(ConsumerRecord<String, String> record, String key) {
        Header h = record.headers().lastHeader(key);
        return h != null ? new String(h.value(), StandardCharsets.UTF_8) : null;
    }

    @Override
    public void close() {
        consumer.close();
    }

    private static void ensureTopicsExist(String bootstrapServers) {
        Properties adminProps = new Properties();
        adminProps.put(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers);
        try (AdminClient admin = AdminClient.create(adminProps)) {
            Set<String> existing = admin.listTopics().names().get(20, TimeUnit.SECONDS);
            List<NewTopic> missing = ALL_LEND_TOPICS.stream()
                    .filter(t -> !existing.contains(t))
                    .map(t -> new NewTopic(t, 1, (short) 1))
                    .toList();
            if (!missing.isEmpty()) {
                admin.createTopics(missing).all().get(20, TimeUnit.SECONDS);
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted ensuring Kafka topics", ex);
        } catch (Exception ex) {
            throw new IllegalStateException("Failed ensuring LEND Kafka topics", ex);
        }
    }
}
