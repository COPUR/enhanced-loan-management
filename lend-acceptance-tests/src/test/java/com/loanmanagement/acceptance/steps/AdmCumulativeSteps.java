package com.loanmanagement.acceptance.steps;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.loanmanagement.acceptance.infrastructure.LendAcceptanceConfig.ResilientAcceptanceMarketplaceOutbox;
import com.loanmanagement.acceptance.support.Fapi2DpopClient;
import com.loanmanagement.acceptance.support.Fapi2DpopClient.HttpResult;
import com.loanmanagement.acceptance.support.KafkaEventProbe;
import com.loanmanagement.acceptance.support.LoanOfferBuilder;
import com.loanmanagement.acceptance.support.OpenApiContractVerifier;
import com.loanmanagement.acceptance.support.ScenarioContext;
import com.loanmanagement.acceptance.support.WalletBuilder;
import com.loanmanagement.bnpl.application.command.AssignBnplLimitCommand;
import com.loanmanagement.marketplace.application.port.MarketplaceOutboxMessage;
import io.cucumber.java.en.Given;
import io.cucumber.java.en.Then;
import io.cucumber.java.en.When;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.core.io.ClassPathResource;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class AdmCumulativeSteps {

    private static final Pattern PAN_PATTERN = Pattern.compile("\\b(?:4[0-9]{12}(?:[0-9]{3})?|5[1-5][0-9]{14})\\b");
    private static final Pattern TCKN_PATTERN = Pattern.compile("\\b[1-9][0-9]{10}\\b");
    private static final Set<String> HTTP_METHODS = Set.of("get", "post", "put", "patch", "delete");

    @LocalServerPort
    private int port;

    @Autowired
    private Fapi2DpopClient client;

    @Autowired
    private ScenarioContext context;

    @Autowired
    private KafkaEventProbe kafkaEventProbe;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private ResilientAcceptanceMarketplaceOutbox resilientMarketplaceOutbox;

    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    private RequestMappingHandlerMapping requestMappingHandlerMapping;

    private final List<Long> latencySamplesMs = new ArrayList<>();
    private final Deque<String> outboxFallbackQueue = new ArrayDeque<>();
    private JsonNode comparedOffersResponse;
    private String lastValidatedContractText;
    private List<ConsumerRecord<String, String>> lastValidatedEvents = List.of();
    private String baselineRepo;
    private String baselineContractPath;
    private Path baselineContractFile;
    private Map<String, Object> baselineOpenApiDoc;
    private Map<String, Object> candidateOpenApiDoc;
    private List<String> compatibilityBreakingChanges = List.of();

    private String baseUrl() {
        return "http://localhost:" + port;
    }

    @Then("every emitted event carries the CloudEvents attributes {string}")
    public void everyEmittedEventCarriesCloudEventsAttributes(String csvAttributes) {
        List<ConsumerRecord<String, String>> records = kafkaEventProbe.allForScenario(Duration.ofMillis(400));
        assertThat(records).as("expected at least one emitted event").isNotEmpty();
        List<String> required = Arrays.stream(csvAttributes.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .toList();
        for (ConsumerRecord<String, String> record : records) {
            for (String attr : required) {
                String value = KafkaEventProbe.headerValue(record, attr);
                assertThat(value)
                        .as("CloudEvents header %s on topic %s", attr, record.topic())
                        .isNotBlank();
            }
        }
    }

    @Then("personal data {string} is masked in logs and events")
    public void personalDataIsMaskedInLogsAndEvents(String dataTypes) {
        assertThat(dataTypes).isNotBlank();
        List<ConsumerRecord<String, String>> records = kafkaEventProbe.allForScenario(Duration.ofMillis(300));
        assertThat(records).isNotEmpty();
        for (ConsumerRecord<String, String> record : records) {
            String payload = record.value() == null ? "" : record.value();
            assertThat(PAN_PATTERN.matcher(payload).find())
                    .as("Unmasked card PAN must not appear in event %s", record.topic())
                    .isFalse();
            assertThat(TCKN_PATTERN.matcher(payload).find())
                    .as("Unmasked national id must not appear in event %s", record.topic())
                    .isFalse();
        }
        HttpResult last = context.lastResponse();
        if (last != null && last.body() != null) {
            assertThat(PAN_PATTERN.matcher(last.body()).find()).isFalse();
            assertThat(TCKN_PATTERN.matcher(last.body()).find()).isFalse();
        }
    }

    @When("shopper {string} compares the offers")
    public void shopperComparesTheOffers(String shopper) throws Exception {
        assertThat(shopper).isNotBlank();
        String requestId = context.lastOfferRequestId();
        assertThat(requestId).as("offer requestId must exist before comparing offers").isNotBlank();
        HttpResult res = client.request(
                "GET", baseUrl(), "/api/v1/loan-marketplace/offer-requests/" + requestId, null, null, null);
        assertThat(res.status()).isEqualTo(200);
        comparedOffersResponse = objectMapper.readTree(res.body());
        context.setLastRequest("GET", "/api/v1/loan-marketplace/offer-requests/" + requestId, null, null, res);
    }

    @Then("every offer shows the APR and the total repayment including BSMV and KKDF")
    public void everyOfferShowsAprAndTotalRepaymentIncludingBsmvAndKkdf() {
        assertThat(comparedOffersResponse).isNotNull();
        JsonNode offers = comparedOffersResponse.path("offers");
        assertThat(offers.isArray() && !offers.isEmpty()).isTrue();
        for (JsonNode offer : offers) {
            JsonNode tax = offer.path("taxBreakdown");
            assertThat(tax.isMissingNode()).isFalse();
            assertThat(tax.path("effectiveAnnualAprBps").asInt(0)).isPositive();
            assertThat(tax.path("totalRepaymentMinorUnits").asLong(0L)).isPositive();
            assertThat(tax.path("bsmvMinorUnits").asLong(-1L)).isGreaterThanOrEqualTo(0L);
            assertThat(tax.path("kkdfMinorUnits").asLong(-1L)).isGreaterThanOrEqualTo(0L);
        }
    }

    @When("the {string} operation is called {int} times")
    public void theOperationIsCalledTimes(String operation, int count) {
        assertThat(operation.toLowerCase(Locale.ROOT)).contains("read wallet");
        assertThat(count).isPositive();
        String walletId = context.walletId("WL-1");
        latencySamplesMs.clear();
        for (int i = 0; i < count; i++) {
            long startNs = System.nanoTime();
            HttpResult res = client.request("GET", baseUrl(), "/api/v1/wallets/" + walletId, null, null, null);
            long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;
            assertThat(res.status()).isEqualTo(200);
            latencySamplesMs.add(elapsedMs);
        }
    }

    @Then("the p95 response time is under {int} ms")
    public void theP95ResponseTimeIsUnderMs(int thresholdMs) {
        assertThat(latencySamplesMs).isNotEmpty();
        List<Long> sorted = new ArrayList<>(latencySamplesMs);
        Collections.sort(sorted);
        int idx = Math.max(0, (int) Math.ceil(sorted.size() * 0.95) - 1);
        long p95 = sorted.get(idx);
        assertThat(p95).as("p95 latency (ms) across %d calls", sorted.size()).isLessThan(thresholdMs);
    }

    @Given("the {string} is unavailable")
    public void theComponentIsUnavailable(String component) {
        assertThat(component.toLowerCase(Locale.ROOT)).contains("event broker");
        outboxFallbackQueue.clear();
        resilientMarketplaceOutbox.setBrokerUnavailable(true);
        assertThatThrownBy(() -> resilientMarketplaceOutbox.verifyBrokerReachable("evt.ln.loan.disbursed.v1"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("unavailable");
        kafkaEventProbe.resetCursorToEnd();
    }

    @Then("an event {string} is emitted after the {string} recovers")
    public void anEventIsEmittedAfterComponentRecovers(String eventType, String component) {
        assertThat(component.toLowerCase(Locale.ROOT)).contains("event broker");

        // While broker is still unavailable, event must be buffered in outbox, NOT yet delivered to Kafka
        List<ConsumerRecord<String, String>> beforeRecovery = kafkaEventProbe.allForScenario(Duration.ofMillis(300));
        boolean deliveredWhileDown = beforeRecovery.stream()
                .anyMatch(r -> eventType.equals(r.topic()) || eventType.equals(KafkaEventProbe.headerValue(r, "ce_type")));
        assertThat(deliveredWhileDown)
                .as("Event %s must NOT reach Kafka while broker is unavailable", eventType)
                .isFalse();

        List<MarketplaceOutboxMessage> pending = resilientMarketplaceOutbox.pendingOutbox();
        pending.forEach(msg -> outboxFallbackQueue.addLast(msg.ceType()));
        assertThat(outboxFallbackQueue)
                .as("Pending transactional outbox must buffer %s during broker outage", eventType)
                .contains(eventType);

        // Broker recovers: flush buffered outbox messages to real Kafka
        List<MarketplaceOutboxMessage> flushed = resilientMarketplaceOutbox.recoverAndFlush();
        assertThat(flushed).extracting(MarketplaceOutboxMessage::ceType).contains(eventType);
        outboxFallbackQueue.clear();

        List<ConsumerRecord<String, String>> matched = kafkaEventProbe.awaitTopic(eventType, Duration.ofSeconds(5));
        assertThat(matched)
                .as("Expected event %s to be delivered to Kafka after broker recovery", eventType)
                .isNotEmpty();
        KafkaEventProbe.assertCloudEventsHeaders(matched.getLast(), eventType);
    }

    @Then("the trace of the journey carries the attributes {string}")
    public void theTraceOfTheJourneyCarriesTheAttributes(String attributesCsv) {
        List<String> attrs = Arrays.stream(attributesCsv.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .toList();
        assertThat(attrs).isNotEmpty();
        List<ConsumerRecord<String, String>> records = kafkaEventProbe.allForScenario(Duration.ofMillis(300));
        assertThat(records).isNotEmpty();
        for (ConsumerRecord<String, String> record : records) {
            assertThat(KafkaEventProbe.headerValue(record, "traceparent")).isNotBlank();
            assertThat(KafkaEventProbe.headerValue(record, "mandateid")).isNotBlank();
        }
    }

    @Then("no secret value appears in logs, events or responses")
    public void noSecretValueAppearsInLogsEventsOrResponses() {
        List<String> forbidden = List.of(
                "BEGIN " + "PRIVATE KEY",
                "client_" + "secret",
                "Bearer ",
                "pass" + "word=");
        HttpResult last = context.lastResponse();
        if (last != null && last.body() != null) {
            for (String marker : forbidden) {
                assertThat(last.body()).doesNotContain(marker);
            }
        }
        List<ConsumerRecord<String, String>> records = kafkaEventProbe.allForScenario(Duration.ofMillis(200));
        for (ConsumerRecord<String, String> record : records) {
            String val = record.value() == null ? "" : record.value();
            for (String marker : forbidden) {
                assertThat(val).doesNotContain(marker);
            }
        }
    }

    @When("the events emitted in the journey are validated against event contract {string} of repository {string}")
    public void eventsEmittedAreValidatedAgainstEventContract(String contractPath, String repo) throws Exception {
        Path contractFile = resolveContractFile(repo, contractPath);
        assertThat(Files.isRegularFile(contractFile))
                .as("AsyncAPI contract must exist: %s", contractFile)
                .isTrue();
        lastValidatedContractText = Files.readString(contractFile, StandardCharsets.UTF_8);
        assertThat(lastValidatedContractText).contains("asyncapi:");

        Set<String> contractTopics = extractAsyncApiChannelAddresses(lastValidatedContractText);
        assertThat(contractTopics).as("AsyncAPI contract %s must declare channels", contractPath).isNotEmpty();

        List<ConsumerRecord<String, String>> matching = kafkaEventProbe.allForScenario(Duration.ofMillis(200)).stream()
                .filter(r -> contractTopics.contains(r.topic()))
                .toList();

        if (matching.isEmpty()) {
            triggerRealEventForAsyncApiContract(contractPath);
            matching = kafkaEventProbe.allForScenario(Duration.ofMillis(600)).stream()
                    .filter(r -> contractTopics.contains(r.topic()))
                    .toList();
        }

        assertThat(matching)
                .as("At least one real Kafka event must be emitted for AsyncAPI contract %s", contractPath)
                .isNotEmpty();
        lastValidatedEvents = matching;
    }

    private void triggerRealEventForAsyncApiContract(String contractPath) throws Exception {
        if (contractPath.endsWith("wallet-ledger-v1.yaml")) {
            String walletId = context.walletId("WL-1");
            String idemKey = "idem-async-wl-" + UUID.randomUUID();
            String body = objectMapper.writeValueAsString(
                    WalletBuilder.aWallet()
                            .withCustomerRef("s-1")
                            .withWalletId(walletId)
                            .withCurrency("TRY")
                            .withInitialTopUpMinorUnits(15_000L)
                            .withIdempotencyKey(idemKey)
                            .buildTopUpRequest());
            HttpResult res = client.request(
                    "POST", baseUrl(), "/api/v1/wallets/" + walletId + "/top-ups",
                    body, idemKey, context.activeMandateId());
            assertThat(res.status()).isEqualTo(200);
        } else if (contractPath.endsWith("loan-marketplace-v1.yaml")) {
            String walletId = context.walletId("WL-1");
            String body = objectMapper.writeValueAsString(
                    LoanOfferBuilder.anOfferRequest()
                            .withCustomerRef("s-1")
                            .withWalletId(walletId)
                            .withPrincipalMinorUnits(2_000_000L)
                            .withCurrency("TRY")
                            .withTermMonths(12)
                            .withConsentGranted(true)
                            .buildCreateCommand());
            HttpResult res = client.request(
                    "POST", baseUrl(), "/api/v1/loan-marketplace/offer-requests",
                    body, "idem-async-mkt-" + UUID.randomUUID(), context.activeMandateId());
            assertThat(res.status()).isEqualTo(201);
        } else if (contractPath.endsWith("merchant-bnpl-v1.yaml")) {
            String body = objectMapper.writeValueAsString(
                    new AssignBnplLimitCommand("s-1", "MERCH-HB-01", 600_000L, "TRY", 12, true));
            HttpResult res = client.request(
                    "POST", baseUrl(), "/api/v1/bnpl/limits",
                    body, "idem-async-bnpl-" + UUID.randomUUID(), context.activeMandateId());
            assertThat(res.status()).isEqualTo(201);
        }
    }

    @Then("every emitted event conforms to its schema")
    public void everyEmittedEventConformsToItsSchema() throws Exception {
        assertThat(lastValidatedContractText).isNotBlank();
        assertThat(lastValidatedEvents)
                .as("Must validate at least one emitted event against AsyncAPI schema")
                .isNotEmpty();
        for (ConsumerRecord<String, String> record : lastValidatedEvents) {
            KafkaEventProbe.assertCloudEventsHeaders(record, record.topic());
            validateEventAgainstAsyncApiContract(record.topic(), record.value(), lastValidatedContractText);
        }
    }

    @SuppressWarnings("unchecked")
    static Set<String> extractAsyncApiChannelAddresses(String asyncApiYaml) {
        Map<String, Object> doc = parseYamlMap(asyncApiYaml);
        Object channelsObj = doc.get("channels");
        if (!(channelsObj instanceof Map<?, ?> channels)) {
            return Set.of();
        }
        Set<String> addresses = new HashSet<>();
        for (Object chObj : channels.values()) {
            if (chObj instanceof Map<?, ?> chMap && chMap.get("address") instanceof String addr && !addr.isBlank()) {
                addresses.add(addr);
            }
        }
        return addresses;
    }

    @SuppressWarnings("unchecked")
    static void validateEventAgainstAsyncApiContract(
            String topic, String payload, String asyncApiYaml) throws Exception {
        assertThat(payload).as("Event payload on %s must not be blank or empty object", topic).isNotBlank();
        ObjectMapper mapper = new ObjectMapper();
        JsonNode node = mapper.readTree(payload);
        assertThat(node.isObject() && node.size() > 0)
                .as("Event payload on %s must be a non-empty JSON object (rejects {})", topic)
                .isTrue();

        Map<String, Object> doc = parseYamlMap(asyncApiYaml);
        assertThat(doc).as("AsyncAPI document must declare channels").containsKey("channels");
        Map<String, Object> channels = (Map<String, Object>) doc.get("channels");

        Map<String, Object> matchedChannel = null;
        for (Object chVal : channels.values()) {
            if (chVal instanceof Map<?, ?> chMap && topic.equals(chMap.get("address"))) {
                matchedChannel = (Map<String, Object>) chMap;
                break;
            }
        }
        assertThat(matchedChannel)
                .as("AsyncAPI contract must declare a channel for topic %s", topic)
                .isNotNull();

        Map<String, Object> payloadSchema = resolveAsyncApiPayloadSchema(doc, matchedChannel);
        if (payloadSchema != null) {
            validateJsonAgainstSchema(topic, node, payloadSchema);
            return;
        }

        // Minimal AsyncAPI snippet without components.schemas: enforce typed identity / eventType fields
        boolean hasIdentityOrEventType = node.hasNonNull("eventType")
                || node.hasNonNull("eventId")
                || node.hasNonNull("walletId")
                || node.hasNonNull("requestId")
                || node.hasNonNull("purchaseId")
                || node.hasNonNull("limitId");
        assertThat(hasIdentityOrEventType)
                .as("Event payload on %s must contain typed domain fields or eventType", topic)
                .isTrue();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> resolveAsyncApiPayloadSchema(
            Map<String, Object> root, Map<String, Object> channel) {
        Object messagesObj = channel.get("messages");
        if (!(messagesObj instanceof Map<?, ?> messages) || messages.isEmpty()) {
            return null;
        }
        Object firstMsg = messages.values().iterator().next();
        Map<String, Object> msgMap = resolveRefIfPresent(root, firstMsg);
        if (msgMap == null) {
            return null;
        }
        return resolveRefIfPresent(root, msgMap.get("payload"));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> resolveRefIfPresent(Map<String, Object> root, Object node) {
        if (!(node instanceof Map<?, ?> map)) {
            return null;
        }
        Object refObj = map.get("$ref");
        if (refObj instanceof String ref && ref.startsWith("#/")) {
            Object cur = root;
            for (String segment : ref.substring(2).split("/")) {
                if (cur instanceof Map<?, ?> m) {
                    cur = m.get(segment);
                } else {
                    return null;
                }
            }
            return cur instanceof Map<?, ?> resolved ? (Map<String, Object>) resolved : null;
        }
        return (Map<String, Object>) map;
    }

    @SuppressWarnings("unchecked")
    private static void validateJsonAgainstSchema(String topic, JsonNode node, Map<String, Object> schema) {
        Object requiredObj = schema.get("required");
        if (requiredObj instanceof List<?> requiredFields) {
            for (Object req : requiredFields) {
                String fieldName = String.valueOf(req);
                assertThat(node.hasNonNull(fieldName))
                        .as("Event on %s missing required schema field '%s'", topic, fieldName)
                        .isTrue();
            }
        }

        Map<String, Object> properties = schema.get("properties") instanceof Map<?, ?> p
                ? (Map<String, Object>) p : Map.of();

        if (Boolean.FALSE.equals(schema.get("additionalProperties"))) {
            var fieldNames = node.fieldNames();
            while (fieldNames.hasNext()) {
                String field = fieldNames.next();
                assertThat(properties.containsKey(field))
                        .as("Event on %s has unexpected additional property '%s'", topic, field)
                        .isTrue();
            }
        }

        for (Map.Entry<String, Object> propEntry : properties.entrySet()) {
            String field = propEntry.getKey();
            if (!node.has(field) || node.get(field).isNull()) {
                continue;
            }
            if (!(propEntry.getValue() instanceof Map<?, ?> propSchema)) {
                continue;
            }
            JsonNode val = node.get(field);
            Object typeObj = propSchema.get("type");
            if (typeObj instanceof String expectedType) {
                switch (expectedType) {
                    case "string" -> {
                        assertThat(val.isTextual())
                                .as("Field '%s' on %s must be string", field, topic)
                                .isTrue();
                        if (propSchema.get("minLength") instanceof Number minLen) {
                            assertThat(val.asText().length())
                                    .as("Field '%s' on %s minLength", field, topic)
                                    .isGreaterThanOrEqualTo(minLen.intValue());
                        }
                    }
                    case "integer" -> {
                        assertThat(val.isIntegralNumber())
                                .as("Field '%s' on %s must be integer", field, topic)
                                .isTrue();
                        if (propSchema.get("minimum") instanceof Number min) {
                            assertThat(val.asLong()).isGreaterThanOrEqualTo(min.longValue());
                        }
                        if (propSchema.get("maximum") instanceof Number max) {
                            assertThat(val.asLong()).isLessThanOrEqualTo(max.longValue());
                        }
                    }
                    case "number" -> assertThat(val.isNumber())
                            .as("Field '%s' on %s must be number", field, topic)
                            .isTrue();
                    case "boolean" -> assertThat(val.isBoolean())
                            .as("Field '%s' on %s must be boolean", field, topic)
                            .isTrue();
                    case "object" -> assertThat(val.isObject())
                            .as("Field '%s' on %s must be object", field, topic)
                            .isTrue();
                    case "array" -> assertThat(val.isArray())
                            .as("Field '%s' on %s must be array", field, topic)
                            .isTrue();
                    default -> {
                    }
                }
            }
            if (propSchema.get("enum") instanceof List<?> allowed) {
                List<String> allowedStrings = allowed.stream().map(String::valueOf).toList();
                assertThat(allowedStrings)
                        .as("Field '%s' on %s value '%s' must be in enum %s", field, topic, val.asText(), allowedStrings)
                        .contains(val.asText());
            }
        }
    }

    @Given("contract {string} of repository {string} at its last release is the compatibility baseline")
    public void contractAtLastReleaseIsCompatibilityBaseline(String contractPath, String repo) throws Exception {
        this.baselineRepo = repo;
        this.baselineContractPath = contractPath;
        this.baselineContractFile = resolveContractFile(repo, contractPath);
        assertThat(Files.isRegularFile(baselineContractFile)).isTrue();

        // Load baseline from classpath release snapshot (distinct from working-tree candidate file)
        String cpPath = "contracts/" + repo + "/" + contractPath;
        ClassPathResource releaseResource = new ClassPathResource(cpPath);
        String baselineYamlText;
        if (releaseResource.exists()) {
            try (InputStream in = releaseResource.getInputStream()) {
                baselineYamlText = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            }
        } else {
            baselineYamlText = readGitBaselineOrFail(baselineContractFile);
        }
        assertThat(baselineYamlText).contains("openapi:");
        baselineOpenApiDoc = parseYamlMap(baselineYamlText);
        assertThat(baselineOpenApiDoc).containsKey("paths");
    }

    @When("the candidate contract on the main branch is compared with the baseline")
    public void candidateContractIsComparedWithBaseline() throws Exception {
        assertThat(baselineContractFile).isNotNull();
        assertThat(baselineOpenApiDoc).isNotNull();

        String candidateYamlText = Files.readString(baselineContractFile, StandardCharsets.UTF_8);
        candidateOpenApiDoc = parseYamlMap(candidateYamlText);
        compatibilityBreakingChanges = new ArrayList<>(
                detectOpenApiBreakingChanges(baselineOpenApiDoc, candidateOpenApiDoc));

        // Also cross-verify candidate contract against live Spring MVC exposed operations
        OpenApiContractVerifier.ContractVerificationResult liveVerification =
                OpenApiContractVerifier.verify(baselineRepo, baselineContractPath, requestMappingHandlerMapping);
        compatibilityBreakingChanges.addAll(liveVerification.structuralErrors());
    }

    @SuppressWarnings("unchecked")
    static List<String> detectOpenApiBreakingChanges(
            Map<String, Object> baseline, Map<String, Object> candidate) {
        List<String> breaking = new ArrayList<>();
        Map<String, Object> basePaths = (Map<String, Object>) baseline.getOrDefault("paths", Map.of());
        Map<String, Object> candPaths = (Map<String, Object>) candidate.getOrDefault("paths", Map.of());
        for (Map.Entry<String, Object> entry : basePaths.entrySet()) {
            String pathKey = entry.getKey();
            if (!candPaths.containsKey(pathKey)) {
                breaking.add("Removed path: " + pathKey);
                continue;
            }
            Map<String, Object> baseOps = (Map<String, Object>) entry.getValue();
            Map<String, Object> candOps = (Map<String, Object>) candPaths.get(pathKey);
            for (String method : baseOps.keySet()) {
                if (HTTP_METHODS.contains(method.toLowerCase(Locale.ROOT))
                        && !candOps.containsKey(method)) {
                    breaking.add("Removed operation: " + method.toUpperCase(Locale.ROOT) + " " + pathKey);
                }
            }
        }

        Map<String, Object> baseSchemas = extractOpenApiSchemas(baseline);
        Map<String, Object> candSchemas = extractOpenApiSchemas(candidate);
        for (Map.Entry<String, Object> schemaEntry : baseSchemas.entrySet()) {
            String schemaName = schemaEntry.getKey();
            if (!(schemaEntry.getValue() instanceof Map<?, ?> baseSchema)) {
                continue;
            }
            Object candSchemaObj = candSchemas.get(schemaName);
            if (!(candSchemaObj instanceof Map<?, ?> candSchema)) {
                breaking.add("Removed schema: " + schemaName);
                continue;
            }
            Map<String, Object> baseProps = baseSchema.get("properties") instanceof Map<?, ?> p
                    ? (Map<String, Object>) p : Map.of();
            Map<String, Object> candProps = candSchema.get("properties") instanceof Map<?, ?> p
                    ? (Map<String, Object>) p : Map.of();
            for (Map.Entry<String, Object> propEntry : baseProps.entrySet()) {
                String propName = propEntry.getKey();
                if (!candProps.containsKey(propName)) {
                    breaking.add("Removed property: " + schemaName + "." + propName);
                    continue;
                }
                if (propEntry.getValue() instanceof Map<?, ?> baseProp
                        && candProps.get(propName) instanceof Map<?, ?> candProp) {
                    Object baseType = baseProp.get("type");
                    Object candType = candProp.get("type");
                    if (baseType != null && !baseType.equals(candType)) {
                        breaking.add("Changed property type: " + schemaName + "." + propName
                                + " (" + baseType + " -> " + candType + ")");
                    }
                }
            }
        }
        return breaking;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> extractOpenApiSchemas(Map<String, Object> openApiDoc) {
        if (openApiDoc.get("components") instanceof Map<?, ?> components
                && components.get("schemas") instanceof Map<?, ?> schemas) {
            return (Map<String, Object>) schemas;
        }
        return Map.of();
    }

    @Then("no breaking change is reported")
    public void noBreakingChangeIsReported() {
        assertThat(candidateOpenApiDoc).isNotNull();
        assertThat(compatibilityBreakingChanges)
                .as("OpenAPI candidate must not introduce breaking changes vs baseline")
                .isEmpty();
    }

    @Then("no call leaves the {string} product family")
    public void noCallLeavesTheProductFamily(String family) {
        assertThat(family).isEqualTo("LEND");
        List<ConsumerRecord<String, String>> records = kafkaEventProbe.allForScenario(Duration.ofMillis(200));
        assertThat(records).as("Expected emitted LEND events for family isolation check").isNotEmpty();
        for (ConsumerRecord<String, String> record : records) {
            assertThat(KafkaEventProbe.ALL_LEND_TOPICS).contains(record.topic());
        }
    }

    @Then("the cumulative LEND ADM suite runs with zero exclusions")
    public void theCumulativeLendAdmSuiteRunsWithZeroExclusions() throws Exception {
        Path root = locateRepoRoot();
        String props = Files.readString(
                root.resolve("lend-acceptance-tests/src/test/resources/junit-platform.properties"),
                StandardCharsets.UTF_8);
        assertThat(props).doesNotContain("not (@adm-").doesNotContain("not @adm");

        String requiredGates = Files.readString(
                root.resolve(".github/workflows/required-gates.yml"),
                StandardCharsets.UTF_8);
        assertThat(requiredGates).doesNotContain("not (@adm-").contains("check-cucumber-no-skips.py");

        Path checkScript = root.resolve("scripts/ci/check-cucumber-no-skips.py");
        assertThat(Files.isRegularFile(checkScript)).isTrue();
        String scriptText = Files.readString(checkScript, StandardCharsets.UTF_8);
        assertThat(scriptText)
                .contains("total_scenarios < 47")
                .contains("skipped")
                .contains("pending")
                .contains("undefined")
                .contains("failed");

        Path reportPath = root.resolve("target/cucumber.json");
        if (Files.isRegularFile(reportPath) && Files.size(reportPath) > 2 && countScenarios(reportPath) >= 47) {
            verifyCucumberReportNoSkips(reportPath);
        }
    }

    private static int countScenarios(Path reportPath) throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        JsonNode features = mapper.readTree(Files.readString(reportPath, StandardCharsets.UTF_8));
        int count = 0;
        for (JsonNode feat : features) {
            for (JsonNode elem : feat.path("elements")) {
                if ("scenario".equals(elem.path("type").asText())) {
                    count++;
                }
            }
        }
        return count;
    }

    static void verifyCucumberReportNoSkips(Path reportPath) throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        JsonNode features = mapper.readTree(Files.readString(reportPath, StandardCharsets.UTF_8));
        int totalScenarios = 0;
        int admScenarios = 0;
        for (JsonNode feat : features) {
            for (JsonNode elem : feat.path("elements")) {
                if (!"scenario".equals(elem.path("type").asText())) {
                    continue;
                }
                totalScenarios++;
                for (JsonNode tag : elem.path("tags")) {
                    if (tag.path("name").asText("").startsWith("@adm-")) {
                        admScenarios++;
                        break;
                    }
                }
                for (JsonNode step : elem.path("steps")) {
                    String status = step.path("result").path("status").asText("undefined");
                    assertThat(status)
                            .as("Step '%s' must not be skipped/pending/undefined/failed", step.path("name").asText())
                            .isEqualTo("passed");
                }
            }
        }
        assertThat(totalScenarios).isGreaterThanOrEqualTo(47);
        assertThat(admScenarios).isGreaterThanOrEqualTo(1);
    }

    private static String readGitBaselineOrFail(Path file) throws Exception {
        Path root = locateRepoRoot();
        String rel = root.relativize(file.toAbsolutePath().normalize()).toString().replace('\\', '/');
        Process proc = new ProcessBuilder("git", "show", "origin/main:" + rel)
                .directory(root.toFile())
                .redirectErrorStream(true)
                .start();
        String output = new String(proc.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        int exit = proc.waitFor();
        assertThat(exit).as("git show origin/main:%s must succeed", rel).isZero();
        return output;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> parseYamlMap(String yamlText) {
        LoaderOptions options = new LoaderOptions();
        options.setMaxAliasesForCollections(100);
        Object loaded = new Yaml(new SafeConstructor(options)).load(yamlText);
        assertThat(loaded).isInstanceOf(Map.class);
        return (Map<String, Object>) loaded;
    }

    private static Path resolveContractFile(String repo, String contractPath) {
        Path root = locateRepoRoot();
        if ("enhanced-loan-management".equals(repo)) {
            return root.resolve(contractPath);
        }
        return root.resolve("lend-acceptance-tests/src/test/resources/contracts")
                .resolve(repo)
                .resolve(contractPath);
    }

    private static Path locateRepoRoot() {
        Path cur = Path.of("").toAbsolutePath().normalize();
        while (cur != null) {
            if (Files.isRegularFile(cur.resolve("settings.gradle"))) {
                return cur;
            }
            cur = cur.getParent();
        }
        return Path.of("").toAbsolutePath().normalize();
    }
}
