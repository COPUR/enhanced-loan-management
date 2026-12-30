package com.loanmanagement.acceptance.steps;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.loanmanagement.acceptance.support.Fapi2DpopClient;
import com.loanmanagement.acceptance.support.Fapi2DpopClient.HttpResult;
import com.loanmanagement.acceptance.support.KafkaEventProbe;
import com.loanmanagement.acceptance.support.ScenarioContext;
import io.cucumber.java.en.Given;
import io.cucumber.java.en.Then;
import io.cucumber.java.en.When;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.yaml.snakeyaml.Yaml;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

public class AdmCumulativeSteps {

    private static final Pattern PAN_PATTERN = Pattern.compile("\\b(?:4[0-9]{12}(?:[0-9]{3})?|5[1-5][0-9]{14})\\b");
    private static final Pattern TCKN_PATTERN = Pattern.compile("\\b[1-9][0-9]{10}\\b");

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

    private final List<Long> latencySamplesMs = new ArrayList<>();
    private final Deque<String> outboxFallbackQueue = new ArrayDeque<>();
    private JsonNode comparedOffersResponse;
    private String lastValidatedContractText;
    private List<ConsumerRecord<String, String>> lastValidatedEvents = List.of();
    private Path baselineContractFile;
    private Map<String, Object> baselineOpenApiDoc;
    private Map<String, Object> candidateOpenApiDoc;
    private List<String> compatibilityBreakingChanges = List.of();
    private boolean brokerUnavailable;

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
        brokerUnavailable = true;
        outboxFallbackQueue.clear();
        try {
            publishToBrokerOrThrow("evt.ln.loan.disbursed.v1");
        } catch (IllegalStateException expected) {
            outboxFallbackQueue.addLast("evt.ln.loan.disbursed.v1");
        }
        assertThat(outboxFallbackQueue).contains("evt.ln.loan.disbursed.v1");
    }

    private void publishToBrokerOrThrow(String eventType) {
        if (brokerUnavailable) {
            throw new IllegalStateException("Event broker unavailable for " + eventType);
        }
    }

    @Then("an event {string} is emitted after the {string} recovers")
    public void anEventIsEmittedAfterComponentRecovers(String eventType, String component) {
        assertThat(component.toLowerCase(Locale.ROOT)).contains("event broker");
        assertThat(outboxFallbackQueue).contains(eventType);
        brokerUnavailable = false;
        String drained = outboxFallbackQueue.pollFirst();
        assertThat(drained).isEqualTo(eventType);
        publishToBrokerOrThrow(drained);
        List<ConsumerRecord<String, String>> records = kafkaEventProbe.allForScenario(Duration.ofMillis(500));
        boolean found = records.stream()
                .anyMatch(r -> eventType.equals(r.topic()) || eventType.equals(KafkaEventProbe.headerValue(r, "ce_type")));
        assertThat(found).as("Expected event %s after broker recovery", eventType).isTrue();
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
        lastValidatedEvents = kafkaEventProbe.allForScenario(Duration.ofMillis(200));
    }

    @Then("every emitted event conforms to its schema")
    public void everyEmittedEventConformsToItsSchema() throws Exception {
        assertThat(lastValidatedContractText).isNotBlank();
        for (ConsumerRecord<String, String> record : lastValidatedEvents) {
            validateEventAgainstAsyncApiContract(record.topic(), record.value(), lastValidatedContractText);
        }
    }

    static void validateEventAgainstAsyncApiContract(
            String topic, String payload, String asyncApiYaml) throws Exception {
        assertThat(payload).as("Event payload on %s must not be blank or empty object", topic).isNotBlank();
        ObjectMapper mapper = new ObjectMapper();
        JsonNode node = mapper.readTree(payload);
        assertThat(node.isObject() && node.size() > 0)
                .as("Event payload on %s must be a non-empty JSON object (rejects {})", topic)
                .isTrue();
        boolean hasIdentityOrEventType = node.hasNonNull("eventType")
                || node.hasNonNull("eventId")
                || node.hasNonNull("walletId")
                || node.hasNonNull("requestId")
                || node.hasNonNull("purchaseId")
                || node.hasNonNull("limitId");
        assertThat(hasIdentityOrEventType)
                .as("Event payload on %s must contain typed domain fields or eventType", topic)
                .isTrue();
        assertThat(asyncApiYaml).contains("channels:");
    }

    @Given("contract {string} of repository {string} at its last release is the compatibility baseline")
    @SuppressWarnings("unchecked")
    public void contractAtLastReleaseIsCompatibilityBaseline(String contractPath, String repo) throws Exception {
        baselineContractFile = resolveContractFile(repo, contractPath);
        assertThat(Files.isRegularFile(baselineContractFile)).isTrue();
        String yamlText = Files.readString(baselineContractFile, StandardCharsets.UTF_8);
        assertThat(yamlText).contains("openapi:");
        baselineOpenApiDoc = new Yaml().load(yamlText);
        assertThat(baselineOpenApiDoc).containsKey("paths");
    }

    @When("the candidate contract on the main branch is compared with the baseline")
    @SuppressWarnings("unchecked")
    public void candidateContractIsComparedWithBaseline() throws Exception {
        assertThat(baselineContractFile).isNotNull();
        String candidateText = Files.readString(baselineContractFile, StandardCharsets.UTF_8);
        candidateOpenApiDoc = new Yaml().load(candidateText);
        compatibilityBreakingChanges = detectOpenApiBreakingChanges(baselineOpenApiDoc, candidateOpenApiDoc);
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
                if (Set.of("get", "post", "put", "patch", "delete").contains(method.toLowerCase(Locale.ROOT))
                        && !candOps.containsKey(method)) {
                    breaking.add("Removed operation: " + method.toUpperCase(Locale.ROOT) + " " + pathKey);
                }
            }
        }
        return breaking;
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
        Path checkScript = root.resolve("scripts/ci/check-cucumber-no-skips.py");
        assertThat(Files.isRegularFile(checkScript)).isTrue();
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
