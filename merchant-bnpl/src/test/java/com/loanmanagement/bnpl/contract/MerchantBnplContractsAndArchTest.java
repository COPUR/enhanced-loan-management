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
import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static org.assertj.core.api.Assertions.assertThat;

class MerchantBnplContractsAndArchTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String TRACEPARENT = "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01";

    @Test
    void openApiAsyncApiAndManifestAreValidAndStrict() throws IOException {
        String openApi = readRepoFile("api/openapi/merchant-bnpl-v1.yaml");
        assertThat(openApi).startsWith("openapi: 3.1.0");
        assertThat(openApi).contains("jsonSchemaDialect: https://json-schema.org/draft/2020-12/schema");
        assertThat(openApi).contains("/api/v1/bnpl/limits:");
        assertThat(openApi).contains("/api/v1/bnpl/purchases:");
        assertThat(openApi).contains("/api/v1/bnpl/collections/run:");
        assertThat(openApi).contains("FAPI2_DPoP");
        assertThat(openApi).contains("Authorization");
        assertThat(openApi).contains("DPoP");
        assertThat(openApi).contains("X-FAPI-Interaction-ID");
        assertThat(openApi).contains("traceparent");
        assertThat(openApi).contains("Idempotency-Key");

        String manifest = readRepoFile("api-manifest.yaml");
        assertThat(manifest).contains("api/openapi/merchant-bnpl-v1.yaml");
        assertThat(manifest).contains("api/asyncapi/merchant-bnpl-v1.yaml");
    }

    @Test
    @SuppressWarnings("unchecked")
    void allSerializedOutboxPayloadsConformStrictlyToAsyncApiSchema() throws IOException {
        Map<String, Object> asyncSpec = new Yaml().load(readRepoFile("api/asyncapi/merchant-bnpl-v1.yaml"));
        Map<String, Object> components = (Map<String, Object>) asyncSpec.get("components");
        Map<String, Object> messages = (Map<String, Object>) components.get("messages");
        Map<String, Object> schemas = (Map<String, Object>) components.get("schemas");

        KafkaBnplOutboxAdapter outbox = new KafkaBnplOutboxAdapter(null);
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

        List<BnplOutboxMessage> emitted = outbox.snapshot();
        assertThat(emitted).extracting(BnplOutboxMessage::ceType)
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

        Pattern tracePattern = Pattern.compile("^00-[0-9a-f]{32}-[0-9a-f]{16}-[0-9a-f]{2}$");
        for (BnplOutboxMessage msg : emitted) {
            assertThat(msg.ceId()).isNotBlank();
            assertThat(msg.ceSpecVersion()).isEqualTo("1.0");
            assertThat(msg.ceSource()).isNotBlank();
            assertThat(msg.ceTime()).isNotNull();
            assertThat(tracePattern.matcher(msg.traceparent()).matches()).isTrue();

            String msgName = topicToMessageName.get(msg.ceType());
            assertThat(msgName).isNotNull();
            Map<String, Object> msgSpec = (Map<String, Object>) messages.get(msgName);
            String payloadRef = ((Map<String, String>) msgSpec.get("payload")).get("$ref");
            String schemaName = payloadRef.substring(payloadRef.lastIndexOf('/') + 1);
            Map<String, Object> payloadSchema = (Map<String, Object>) schemas.get(schemaName);
            List<String> requiredFields = (List<String>) payloadSchema.get("required");
            Map<String, Object> props = (Map<String, Object>) payloadSchema.get("properties");

            JsonNode json = MAPPER.readTree(msg.payloadJson());
            assertThat(json.isObject()).isTrue();
            for (String req : requiredFields) {
                assertThat(json.hasNonNull(req))
                        .as("Event %s missing required field %s", msg.ceType(), req)
                        .isTrue();
            }
            if (Boolean.FALSE.equals(payloadSchema.get("additionalProperties"))) {
                json.fieldNames().forEachRemaining(field ->
                        assertThat(props).as("Unexpected additionalProperty %s in %s", field, msg.ceType())
                                .containsKey(field));
            }
            if (json.has("currency")) {
                assertThat(json.get("currency").asText()).matches("^[A-Z]{3}$");
            }
            if (json.has("fundingRail")) {
                assertThat(json.get("fundingRail").asText()).isIn("SAVED_CARD", "FAMILY_WALLET");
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
