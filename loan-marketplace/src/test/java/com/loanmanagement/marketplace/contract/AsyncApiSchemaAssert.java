package com.loanmanagement.marketplace.contract;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.loanmanagement.marketplace.application.port.MarketplaceOutboxMessage;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.header.Header;
import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

public final class AsyncApiSchemaAssert {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Pattern W3C_TRACEPARENT_PATTERN = Pattern.compile(
            "^00-(?!0{32})[0-9a-f]{32}-(?!0{16})[0-9a-f]{16}-[0-9a-f]{2}$");

    private final Map<String, Map<String, Object>> schemaByAddress;
    private final List<String> requiredHeaderNames;

    private AsyncApiSchemaAssert(
            Map<String, Map<String, Object>> schemaByAddress,
            List<String> requiredHeaderNames) {
        this.schemaByAddress = schemaByAddress;
        this.requiredHeaderNames = requiredHeaderNames;
    }

    @SuppressWarnings("unchecked")
    public static AsyncApiSchemaAssert loadFromRepo() throws IOException {
        Path root = locateRepoRoot();
        String raw = Files.readString(root.resolve("api/asyncapi/loan-marketplace-v1.yaml"));
        Map<String, Object> spec = new Yaml().load(raw);
        Map<String, Object> components = (Map<String, Object>) spec.get("components");
        Map<String, Object> schemas = (Map<String, Object>) components.get("schemas");
        Map<String, Object> messages = (Map<String, Object>) components.get("messages");
        Map<String, Object> channels = (Map<String, Object>) spec.get("channels");

        Map<String, Map<String, Object>> byAddress = new HashMap<>();
        for (Object channelObj : channels.values()) {
            Map<String, Object> channel = (Map<String, Object>) channelObj;
            String address = (String) channel.get("address");
            Map<String, Object> channelMsgs = (Map<String, Object>) channel.get("messages");
            Map<String, Object> firstMsgRef = (Map<String, Object>) channelMsgs.values().iterator().next();
            String msgName = extractRefName((String) firstMsgRef.get("$ref"));
            Map<String, Object> msgDef = (Map<String, Object>) messages.get(msgName);
            Map<String, Object> payloadRef = (Map<String, Object>) msgDef.get("payload");
            String schemaName = extractRefName((String) payloadRef.get("$ref"));
            byAddress.put(address, (Map<String, Object>) schemas.get(schemaName));
        }

        Map<String, Object> headerSchema = (Map<String, Object>) schemas.get("CloudEventsHeaders");
        List<String> reqHeaders = (List<String>) headerSchema.get("required");
        return new AsyncApiSchemaAssert(byAddress, reqHeaders);
    }

    public Set<String> declaredAddresses() {
        return schemaByAddress.keySet();
    }

    public void assertMatchesOutboxMessage(MarketplaceOutboxMessage message, boolean expectMandateId) throws Exception {
        assertThat(schemaByAddress).containsKey(message.ceType());
        assertThat(message.ceId()).isNotBlank();
        assertThat(message.ceType()).isNotBlank();
        assertThat(message.ceSpecVersion()).isEqualTo("1.0");
        assertThat(message.ceSource()).isNotBlank();
        assertThat(message.ceTime()).isNotNull();
        assertThat(message.traceparent()).matches(W3C_TRACEPARENT_PATTERN);
        if (expectMandateId) {
            assertThat(message.mandateId()).isNotBlank();
        }
        assertPayloadMatchesSchema(message.ceType(), message.payloadJson());
    }

    public void assertMatchesProducerRecord(ProducerRecord<String, String> record, boolean expectMandateId)
            throws Exception {
        String topic = record.topic();
        assertThat(schemaByAddress).containsKey(topic);

        for (String headerName : requiredHeaderNames) {
            Header header = record.headers().lastHeader(headerName);
            assertThat(header)
                    .withFailMessage("Missing required CloudEvents header %s on topic %s", headerName, topic)
                    .isNotNull();
            String value = new String(header.value(), StandardCharsets.UTF_8);
            assertThat(value).isNotBlank();
            switch (headerName) {
                case "ce_type" -> assertThat(value).isEqualTo(topic);
                case "ce_specversion" -> assertThat(value).isEqualTo("1.0");
                case "ce_time" -> Instant.parse(value);
                case "traceparent" -> assertThat(value).matches(W3C_TRACEPARENT_PATTERN);
                default -> { }
            }
        }
        if (expectMandateId) {
            Header mandateHeader = record.headers().lastHeader("mandateid");
            assertThat(mandateHeader).isNotNull();
            assertThat(new String(mandateHeader.value(), StandardCharsets.UTF_8)).isNotBlank();
        }
        assertPayloadMatchesSchema(topic, record.value());
    }

    @SuppressWarnings("unchecked")
    public void assertPayloadMatchesSchema(String address, String jsonPayload) throws Exception {
        Map<String, Object> schema = schemaByAddress.get(address);
        assertThat(schema).withFailMessage("No AsyncAPI schema found for %s", address).isNotNull();

        JsonNode root = MAPPER.readTree(jsonPayload);
        assertThat(root.isObject()).isTrue();

        List<String> required = (List<String>) schema.get("required");
        Map<String, Map<String, Object>> properties = (Map<String, Map<String, Object>>) schema.get("properties");

        Set<String> actualFields = new HashSet<>();
        root.fieldNames().forEachRemaining(actualFields::add);

        assertThat(actualFields).containsAll(required);
        assertThat(properties.keySet())
                .withFailMessage("Extra undeclared fields on %s: actual=%s declared=%s",
                        address, actualFields, properties.keySet())
                .containsAll(actualFields);

        for (Map.Entry<String, Map<String, Object>> entry : properties.entrySet()) {
            String field = entry.getKey();
            JsonNode val = root.get(field);
            if (val == null || val.isNull()) {
                assertThat(required).doesNotContain(field);
                continue;
            }
            Map<String, Object> propSchema = entry.getValue();
            String type = (String) propSchema.get("type");
            String format = (String) propSchema.get("format");
            if ("string".equals(type)) {
                assertThat(val.isTextual())
                        .withFailMessage("Expected string for %s.%s but got %s", address, field, val)
                        .isTrue();
                assertThat(val.asText()).isNotBlank();
                if ("date-time".equals(format)) {
                    Instant.parse(val.asText());
                }
            } else if ("integer".equals(type)) {
                assertThat(val.isIntegralNumber())
                        .withFailMessage("Expected integer for %s.%s but got %s", address, field, val)
                        .isTrue();
            }
        }
    }

    private static String extractRefName(String ref) {
        int idx = ref.lastIndexOf('/');
        return idx >= 0 ? ref.substring(idx + 1) : ref;
    }

    public static Path locateRepoRoot() throws IOException {
        for (Path candidate : List.of(Path.of("."), Path.of(".."), Path.of("../.."))) {
            if (Files.exists(candidate.resolve("settings.gradle"))) {
                return candidate.toAbsolutePath().normalize();
            }
        }
        throw new IOException("Unable to locate repo root");
    }
}
