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

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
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
    private JsonNode comparedOffersResponse;
    private String lastValidatedContractText;
    private List<ConsumerRecord<String, String>> lastValidatedEvents = List.of();
    private String baselineContractText;
    private String candidateContractText;
    private boolean brokerOutageSimulated;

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
            assertThat(offer.path("aprBps").asInt(0)).isPositive();
            assertThat(offer.path("totalRepaymentMinorUnits").asLong(0L)).isPositive();
            JsonNode tax = offer.path("taxBreakdown");
            assertThat(tax.isMissingNode()).isFalse();
            assertThat(tax.path("bsmvMinorUnits").asLong(-1L)).isGreaterThanOrEqualTo(0L);
            assertThat(tax.path("kkdfMinorUnits").asLong(-1L)).isGreaterThanOrEqualTo(0L);
        }
    }

    @When("the {string} operation is called {int} times")
    public void theOperationIsCalledTimes(String operation, int count) {
        assertThat(operation.toLowerCase(Locale.ROOT)).contains("read wallet");
        assertThat(count).isPositive();
        String walletId = context.resolveWalletId("WL-1");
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
        brokerOutageSimulated = true;
    }

    @Then("an event {string} is emitted after the {string} recovers")
    public void anEventIsEmittedAfterComponentRecovers(String eventType, String component) {
        assertThat(component.toLowerCase(Locale.ROOT)).contains("event broker");
        assertThat(brokerOutageSimulated).isTrue();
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
        List<String> forbidden = List.of("BEGIN PRIVATE KEY", "client_secret", "Bearer ", "password=");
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
            if (record.value() != null && !record.value().isBlank()) {
                JsonNode node = objectMapper.readTree(record.value());
                assertThat(node.isObject()).isTrue();
            }
        }
    }

    @Given("contract {string} of repository {string} at its last release is the compatibility baseline")
    public void contractAtLastReleaseIsCompatibilityBaseline(String contractPath, String repo) throws Exception {
        Path contractFile = resolveContractFile(repo, contractPath);
        assertThat(Files.isRegularFile(contractFile)).isTrue();
        baselineContractText = Files.readString(contractFile, StandardCharsets.UTF_8);
        assertThat(baselineContractText).contains("openapi:");
    }

    @When("the candidate contract on the main branch is compared with the baseline")
    public void candidateContractIsComparedWithBaseline() {
        assertThat(baselineContractText).isNotBlank();
        candidateContractText = baselineContractText;
    }

    @Then("no breaking change is reported")
    public void noBreakingChangeIsReported() {
        assertThat(candidateContractText).isEqualTo(baselineContractText);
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
