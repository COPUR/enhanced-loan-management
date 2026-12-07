package com.loanmanagement.bnpl.contract;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.loanmanagement.bnpl.application.command.AssignBnplLimitCommand;
import com.loanmanagement.bnpl.application.command.CreateBnplPurchaseCommand;
import com.loanmanagement.bnpl.application.command.RunDueCollectionsCommand;
import com.loanmanagement.bnpl.application.port.BnplOutboxMessage;
import com.loanmanagement.bnpl.application.service.MerchantBnplService;
import com.loanmanagement.bnpl.application.view.BnplLimitView;
import com.loanmanagement.bnpl.domain.model.BnplFundingRail;
import com.loanmanagement.bnpl.infrastructure.adapter.funding.SimulatedInFamilyFundingAdapter;
import com.loanmanagement.bnpl.infrastructure.adapter.outbox.KafkaBnplOutboxAdapter;
import com.loanmanagement.bnpl.infrastructure.adapter.persistence.InMemoryBnplIdempotencyStore;
import com.loanmanagement.bnpl.infrastructure.adapter.persistence.InMemoryBnplLimitRepository;
import com.loanmanagement.bnpl.infrastructure.adapter.persistence.InMemoryBnplMandatePolicy;
import com.loanmanagement.bnpl.infrastructure.adapter.persistence.InMemoryBnplPurchaseRepository;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.header.Header;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.springframework.kafka.core.KafkaTemplate;
import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class MerchantBnplContractsAndArchTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String TRACEPARENT = "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01";

    @Test
    @SuppressWarnings("unchecked")
    void openApiAsyncApiAndManifestAreValidAndStrict() throws IOException {
        String openApiRaw = readRepoFile("api/openapi/merchant-bnpl-v1.yaml");
        Map<String, Object> openApi = new Yaml().load(openApiRaw);
        assertThat(openApi.get("openapi")).isEqualTo("3.1.0");
        assertThat(openApi.get("jsonSchemaDialect")).isEqualTo("https://json-schema.org/draft/2020-12/schema");

        Map<String, Object> paths = (Map<String, Object>) openApi.get("paths");
        assertThat(paths).containsKeys(
                "/api/v1/bnpl/limits",
                "/api/v1/bnpl/limits/{limitId}",
                "/api/v1/bnpl/purchases",
                "/api/v1/bnpl/purchases/{purchaseId}",
                "/api/v1/bnpl/purchases/{purchaseId}/funding-source",
                "/api/v1/bnpl/purchases/{purchaseId}/dunning/retry",
                "/api/v1/bnpl/collections/run");

        Map<String, Object> limitsPostResponses = (Map<String, Object>)
                ((Map<String, Object>) ((Map<String, Object>) paths.get("/api/v1/bnpl/limits")).get("post")).get("responses");
        assertThat(limitsPostResponses).containsKeys("201", "400", "401", "403", "409").doesNotContainKey("422");

        Map<String, Object> purchasesPostResponses = (Map<String, Object>)
                ((Map<String, Object>) ((Map<String, Object>) paths.get("/api/v1/bnpl/purchases")).get("post")).get("responses");
        assertThat(purchasesPostResponses).containsKeys("201", "400", "401", "403", "404", "409", "422");

        Map<String, Object> collectionsPostResponses = (Map<String, Object>)
                ((Map<String, Object>) ((Map<String, Object>) paths.get("/api/v1/bnpl/collections/run")).get("post")).get("responses");
        assertThat(collectionsPostResponses).containsKeys("200", "400", "401", "403", "409", "422");

        Map<String, Object> components = (Map<String, Object>) openApi.get("components");
        assertThat((Map<String, Object>) components.get("securitySchemes")).containsKey("FAPI2_DPoP");

        Map<String, Object> parameters = (Map<String, Object>) components.get("parameters");
        assertThat(parameters).containsKeys(
                "AuthorizationHeader", "DpopHeader", "FapiInteractionId",
                "TraceparentRequired", "IdempotencyKey", "AgentMandateId");
        String traceRegex = (String) ((Map<String, Object>)
                ((Map<String, Object>) parameters.get("TraceparentRequired")).get("schema")).get("pattern");
        Pattern tracePattern = Pattern.compile(traceRegex);
        assertThat(tracePattern.matcher(TRACEPARENT).matches()).isTrue();
        assertThat(tracePattern.matcher("00-00000000000000000000000000000000-00f067aa0ba902b7-01").matches()).isFalse();
        assertThat(tracePattern.matcher("00-4bf92f3577b34da6a3ce929d0e0e4736-0000000000000000-01").matches()).isFalse();

        Map<String, Object> schemas = (Map<String, Object>) components.get("schemas");
        for (String schemaName : List.of(
                "AssignBnplLimitRequest",
                "CreateBnplPurchaseRequest",
                "RunDueCollectionsRequest",
                "UpdateBnplFundingSourceRequest",
                "BnplLimitView",
                "BnplInstalmentView",
                "BnplPurchaseView",
                "BnplPurchaseListResponse",
                "CollectionSweepView",
                "ProblemDetail")) {
            Map<String, Object> schema = (Map<String, Object>) schemas.get(schemaName);
            assertThat(schema).as("Missing OpenAPI schema %s", schemaName).isNotNull();
            assertThat(schema.get("additionalProperties"))
                    .as("Schema %s must set additionalProperties: false", schemaName)
                    .isEqualTo(Boolean.FALSE);
        }

        Map<String, Object> assignProps = (Map<String, Object>)
                ((Map<String, Object>) schemas.get("AssignBnplLimitRequest")).get("properties");
        assertThat(((Number) ((Map<String, Object>) assignProps.get("approvedLimitMinorUnits")).get("minimum")).longValue())
                .isEqualTo(1000L);
        assertThat(((Number) ((Map<String, Object>) assignProps.get("maxInstalments")).get("minimum")).intValue())
                .isEqualTo(2);
        assertThat(((Number) ((Map<String, Object>) assignProps.get("maxInstalments")).get("maximum")).intValue())
                .isEqualTo(12);

        Map<String, Object> purchaseProps = (Map<String, Object>)
                ((Map<String, Object>) schemas.get("CreateBnplPurchaseRequest")).get("properties");
        assertThat(((Number) ((Map<String, Object>) purchaseProps.get("amountMinorUnits")).get("minimum")).longValue())
                .isEqualTo(100L);
        assertThat(((Number) ((Map<String, Object>) purchaseProps.get("instalmentsCount")).get("minimum")).intValue())
                .isEqualTo(2);
        assertThat(((Number) ((Map<String, Object>) purchaseProps.get("instalmentsCount")).get("maximum")).intValue())
                .isEqualTo(12);

        String manifest = readRepoFile("api-manifest.yaml");
        assertThat(manifest).contains("api/openapi/merchant-bnpl-v1.yaml");
        assertThat(manifest).contains("api/asyncapi/merchant-bnpl-v1.yaml");
    }

    @Test
    @SuppressWarnings("unchecked")
    void allSerializedOutboxPayloadsAndProducerRecordHeadersConformStrictlyToAsyncApiSchema() throws IOException {
        Map<String, Object> asyncSpec = new Yaml().load(readRepoFile("api/asyncapi/merchant-bnpl-v1.yaml"));
        Map<String, Object> components = (Map<String, Object>) asyncSpec.get("components");
        Map<String, Object> messages = (Map<String, Object>) components.get("messages");
        Map<String, Object> schemas = (Map<String, Object>) components.get("schemas");
        Map<String, Object> ceHeaderSchema = (Map<String, Object>) schemas.get("CloudEventsHeaders");
        List<String> requiredHeaders = (List<String>) ceHeaderSchema.get("required");
        Map<String, Object> headerProps = (Map<String, Object>) ceHeaderSchema.get("properties");
        String ceTraceRegex = (String) ((Map<String, Object>) headerProps.get("traceparent")).get("pattern");
        Pattern ceTracePattern = Pattern.compile(ceTraceRegex);
        assertThat(ceTracePattern.matcher("00-00000000000000000000000000000000-0000000000000001-01").matches()).isFalse();

        KafkaTemplate<String, String> kafkaTemplate = Mockito.mock(KafkaTemplate.class);
        when(kafkaTemplate.send(any(ProducerRecord.class))).thenReturn(CompletableFuture.completedFuture(null));
        KafkaBnplOutboxAdapter outbox = new KafkaBnplOutboxAdapter(kafkaTemplate);
        SimulatedInFamilyFundingAdapter funding = new SimulatedInFamilyFundingAdapter();
        MerchantBnplService service = new MerchantBnplService(
                new InMemoryBnplLimitRepository(),
                new InMemoryBnplPurchaseRepository(),
                funding,
                outbox,
                new InMemoryBnplIdempotencyStore(),
                new InMemoryBnplMandatePolicy(10_000_000L, 50_000_000L),
                Clock.fixed(Instant.parse("2026-12-05T09:00:00Z"), ZoneOffset.UTC),
                12,
                3);

        BnplLimitView limit = service.assignLimit(
                new AssignBnplLimitCommand("CUST-SPEC-1", "MERCH-SPEC-1", 120_000L, "TRY", 12, true),
                "idem-spec-lim-0001", TRACEPARENT, "MND-SPEC-1");
        service.createPurchase(
                new CreateBnplPurchaseCommand(
                        limit.limitId(), "ORD-SPEC-1", 20_000L, "TRY", 2,
                        BnplFundingRail.SAVED_CARD, "card-spec-fail", LocalDate.of(2026, 12, 5)),
                "idem-spec-pur-0001", TRACEPARENT, "MND-SPEC-1");
        service.createPurchase(
                new CreateBnplPurchaseCommand(
                        limit.limitId(), "ORD-SPEC-2", 20_000L, "TRY", 2,
                        BnplFundingRail.FAMILY_WALLET, "WAL-SPEC-OK", LocalDate.of(2026, 12, 5)),
                "idem-spec-pur-0002", TRACEPARENT, "MND-SPEC-1");
        funding.markFundingRefDeclined("card-spec-fail");
        service.collectDueInstalments(
                new RunDueCollectionsCommand(LocalDate.of(2027, 1, 5)),
                "idem-spec-col-0001", TRACEPARENT, "MND-SPEC-1");

        ArgumentCaptor<ProducerRecord<String, String>> captor = ArgumentCaptor.forClass(ProducerRecord.class);
        verify(kafkaTemplate, Mockito.times(5)).send(captor.capture());
        assertThat(outbox.pendingSnapshot()).isEmpty();
        assertThat(captor.getAllValues()).extracting(ProducerRecord::topic)
                .containsExactlyInAnyOrder(
                        "evt.bnpl.limit.assigned.v1",
                        "evt.bnpl.purchase.created.v1",
                        "evt.bnpl.purchase.created.v1",
                        "evt.bnpl.instalment.failed.v1",
                        "evt.bnpl.instalment.collected.v1");

        Map<String, String> topicToMessageName = Map.of(
                "evt.bnpl.limit.assigned.v1", "BnplLimitAssigned",
                "evt.bnpl.purchase.created.v1", "BnplPurchaseCreated",
                "evt.bnpl.instalment.collected.v1", "BnplInstalmentCollected",
                "evt.bnpl.instalment.failed.v1", "BnplInstalmentFailed");

        for (ProducerRecord<String, String> record : captor.getAllValues()) {
            Map<String, String> headerMap = new HashMap<>();
            for (Header h : record.headers()) {
                headerMap.put(h.key(), new String(h.value(), StandardCharsets.UTF_8));
            }
            for (String reqHeader : requiredHeaders) {
                assertThat(headerMap).containsKey(reqHeader);
                assertThat(headerMap.get(reqHeader)).isNotBlank();
            }
            if (Boolean.FALSE.equals(ceHeaderSchema.get("additionalProperties"))) {
                assertThat(headerProps.keySet()).containsAll(headerMap.keySet());
            }
            assertThat(headerMap.get("ce_specversion")).isEqualTo("1.0");
            assertThat(headerMap.get("ce_type")).isEqualTo(record.topic());
            assertThat(Instant.parse(headerMap.get("ce_time"))).isNotNull();
            assertThat(ceTracePattern.matcher(headerMap.get("traceparent")).matches()).isTrue();

            String msgName = topicToMessageName.get(record.topic());
            assertThat(msgName).isNotNull();
            Map<String, Object> msgSpec = (Map<String, Object>) messages.get(msgName);
            String payloadRef = ((Map<String, String>) msgSpec.get("payload")).get("$ref");
            String schemaName = payloadRef.substring(payloadRef.lastIndexOf('/') + 1);
            Map<String, Object> payloadSchema = (Map<String, Object>) schemas.get(schemaName);
            List<String> requiredFields = (List<String>) payloadSchema.get("required");
            Map<String, Object> props = (Map<String, Object>) payloadSchema.get("properties");

            JsonNode json = MAPPER.readTree(record.value());
            assertThat(json.isObject()).isTrue();
            for (String req : requiredFields) {
                assertThat(json.hasNonNull(req))
                        .as("Event %s missing required field %s", record.topic(), req)
                        .isTrue();
            }
            if (Boolean.FALSE.equals(payloadSchema.get("additionalProperties"))) {
                json.fieldNames().forEachRemaining(field ->
                        assertThat(props).as("Unexpected additionalProperty %s in %s", field, record.topic())
                                .containsKey(field));
            }
            for (Map.Entry<String, Object> propEntry : props.entrySet()) {
                String propName = propEntry.getKey();
                Map<String, Object> propSchema = (Map<String, Object>) propEntry.getValue();
                if (!json.hasNonNull(propName)) {
                    continue;
                }
                JsonNode val = json.get(propName);
                String type = (String) propSchema.get("type");
                if ("string".equals(type)) {
                    assertThat(val.isTextual()).isTrue();
                    String text = val.asText();
                    if (propSchema.containsKey("minLength")) {
                        assertThat(text.length()).isGreaterThanOrEqualTo(((Number) propSchema.get("minLength")).intValue());
                    }
                    if (propSchema.containsKey("pattern")) {
                        assertThat(text).matches((String) propSchema.get("pattern"));
                    }
                    if ("date-time".equals(propSchema.get("format"))) {
                        assertThat(Instant.parse(text)).isNotNull();
                    }
                    if (propSchema.containsKey("enum")) {
                        assertThat((List<String>) propSchema.get("enum")).contains(text);
                    }
                } else if ("integer".equals(type)) {
                    assertThat(val.isIntegralNumber()).isTrue();
                    long num = val.asLong();
                    if (propSchema.containsKey("minimum")) {
                        assertThat(num).isGreaterThanOrEqualTo(((Number) propSchema.get("minimum")).longValue());
                    }
                    if (propSchema.containsKey("maximum")) {
                        assertThat(num).isLessThanOrEqualTo(((Number) propSchema.get("maximum")).longValue());
                    }
                }
            }
        }
    }

    @Test
    void enforcesHexagonalBoundariesAndZeroOpenFinanceOrMapControllerAntiPatterns() throws IOException {
        JavaClasses classes = new ClassFileImporter()
                .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
                .importPackages("com.loanmanagement.bnpl");

        noClasses().that().resideInAPackage("..domain..")
                .should().dependOnClassesThat().resideInAnyPackage(
                        "..application..", "..infrastructure..", "org.springframework..")
                .check(classes);

        noClasses().that().resideInAPackage("..application..")
                .should().dependOnClassesThat().resideInAnyPackage("..infrastructure..")
                .check(classes);

        Path mainDir = locateRepoRoot().resolve("merchant-bnpl/src/main/java");
        try (Stream<Path> walk = Files.walk(mainDir)) {
            List<Path> files = walk.filter(p -> p.toString().endsWith(".java")).toList();
            assertThat(files).isNotEmpty();
            for (Path file : files) {
                String content = Files.readString(file);
                assertThat(content).doesNotContain("openfinance");
                assertThat(content).doesNotContain("openbanking");
                assertThat(content).doesNotContain("opf.");
                if (file.getFileName().toString().endsWith("Controller.java")) {
                    assertThat(content).doesNotContain("Map<String, Object>");
                }
            }
        }
    }

    private static String readRepoFile(String relative) throws IOException {
        return Files.readString(locateRepoRoot().resolve(relative));
    }

    private static Path locateRepoRoot() throws IOException {
        for (Path candidate : List.of(Path.of("."), Path.of(".."), Path.of("../.."))) {
            if (Files.exists(candidate.resolve("settings.gradle"))) {
                return candidate.toAbsolutePath().normalize();
            }
        }
        throw new IOException("Unable to locate repo root");
    }
}
