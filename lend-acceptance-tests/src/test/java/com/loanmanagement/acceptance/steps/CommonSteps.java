package com.loanmanagement.acceptance.steps;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.loanmanagement.acceptance.infrastructure.LendAcceptanceConfig.ResettableBnplLimitRepository;
import com.loanmanagement.acceptance.infrastructure.LendAcceptanceConfig.ResettableBnplPurchaseRepository;
import com.loanmanagement.acceptance.infrastructure.LendAcceptanceConfig.ResettableDisbursementRepository;
import com.loanmanagement.acceptance.infrastructure.LendAcceptanceConfig.ResettableOfferSessionRepository;
import com.loanmanagement.acceptance.infrastructure.LendAcceptanceConfig.ResilientAcceptanceMarketplaceOutbox;
import com.loanmanagement.acceptance.infrastructure.LendSchemaInitializer;
import com.loanmanagement.acceptance.infrastructure.MutableLendClock;
import com.loanmanagement.bnpl.infrastructure.adapter.persistence.InMemoryBnplCollectionLedger;
import com.loanmanagement.acceptance.support.Fapi2DpopClient;
import com.loanmanagement.acceptance.support.Fapi2DpopClient.HttpResult;
import com.loanmanagement.acceptance.support.KafkaEventProbe;
import com.loanmanagement.acceptance.support.OpenApiContractVerifier;
import com.loanmanagement.acceptance.support.OpenApiContractVerifier.ContractVerificationResult;
import com.loanmanagement.acceptance.support.ScenarioContext;
import com.loanmanagement.acceptance.support.TestcontainersStack;
import com.loanmanagement.acceptance.steps.ParameterTypes.MoneyAmount;
import io.cucumber.java.Before;
import io.cucumber.java.en.Given;
import io.cucumber.java.en.Then;
import io.cucumber.java.en.When;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

public class CommonSteps {

    @LocalServerPort
    private int port;

    @Autowired
    private Fapi2DpopClient client;

    @Autowired
    private ScenarioContext context;

    @Autowired
    private KafkaEventProbe kafkaEventProbe;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private RedisConnectionFactory redisConnectionFactory;

    @Autowired
    private LendSchemaInitializer schemaInitializer;

    @Autowired
    private ResettableOfferSessionRepository offerSessionRepository;

    @Autowired
    private ResettableDisbursementRepository disbursementRepository;

    @Autowired
    private ResettableBnplLimitRepository bnplLimitRepository;

    @Autowired
    private ResettableBnplPurchaseRepository bnplPurchaseRepository;

    @Autowired
    private InMemoryBnplCollectionLedger bnplCollectionLedger;

    @Autowired
    private ResilientAcceptanceMarketplaceOutbox resilientMarketplaceOutbox;

    @Autowired
    private MutableLendClock businessClock;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    private RequestMappingHandlerMapping requestMappingHandlerMapping;

    @Before
    public void resetScenarioState() {
        schemaInitializer.truncateAll();
        try (RedisConnection conn = redisConnectionFactory.getConnection()) {
            conn.serverCommands().flushDb();
        }
        offerSessionRepository.clear();
        disbursementRepository.clear();
        bnplLimitRepository.clear();
        bnplPurchaseRepository.clear();
        bnplCollectionLedger.clear();
        resilientMarketplaceOutbox.reset();
        businessClock.reset();
        TestcontainersStack.resetWireMockDefaults();
        kafkaEventProbe.resetCursorToEnd();
    }

    @Given("the {string} acceptance stack is running")
    @Given("the {quoted} acceptance stack is running in Testcontainers")
    public void acceptanceStackRunning(String family) {
        assertThat(family).isEqualTo("LEND");
        assertThat(TestcontainersStack.allHealthy()).isTrue();
        Integer ping = jdbcTemplate.queryForObject("SELECT 1", Integer.class);
        assertThat(ping).isEqualTo(1);
        HttpResult health = client.request("GET", baseUrl(), "/actuator/health", null, null, null);
        assertThat(health.status()).isEqualTo(200);
        assertThat(health.body()).contains("UP");
    }

    @Given("{role} {string} has passed KYC")
    public void rolePassedKyc(String role, String customerRef) {
        assertThat(role).isIn("customer", "shopper", "driver");
        customerPassedKyc(customerRef);
    }

    @Given("customer {quoted} passed KYC")
    public void customerPassedKyc(String customerRef) {
        HttpResult res = client.request(
                "PUT", baseUrl(), "/api/v1/acceptance/customers/" + customerRef + "/kyc",
                "{\"kycPassed\":true}", null, context.activeMandateId());
        assertThat(res.status()).isEqualTo(204);
    }

    @Given("{role} {string} has failed KYC")
    public void roleFailedKyc(String role, String customerRef) {
        assertThat(role).isIn("customer", "shopper", "driver");
        customerFailedKyc(customerRef);
    }

    @Given("customer {quoted} failed KYC")
    public void customerFailedKyc(String customerRef) {
        HttpResult res = client.request(
                "PUT", baseUrl(), "/api/v1/acceptance/customers/" + customerRef + "/kyc",
                "{\"kycPassed\":false}", null, context.activeMandateId());
        assertThat(res.status()).isEqualTo(204);
    }

    @When("the same request is retried")
    public void retrySameRequest() {
        assertThat(context.lastIdempotencyKey()).isNotBlank();
        replaySameRequest(context.lastIdempotencyKey());
    }

    @When("the same request is replayed with idempotency key {quoted}")
    public void replaySameRequest(String idempotencyKey) {
        assertThat(context.lastHttpMethod()).isNotBlank();
        assertThat(context.lastHttpPath()).isNotBlank();
        HttpResult res = client.request(
                context.lastHttpMethod(),
                baseUrl(),
                context.lastHttpPath(),
                context.lastHttpBody(),
                idempotencyKey,
                context.activeMandateId());
        context.setLastRequest(
                context.lastHttpMethod(),
                context.lastHttpPath(),
                context.lastHttpBody(),
                idempotencyKey,
                res);
        kafkaEventProbe.drainNow();
    }

    @Then("the retry returns the original outcome without a second side effect")
    @Then("the replay returns the original result without a second side effect")
    public void replayReturnsOriginalResult() throws Exception {
        assertThat(context.lastResponse().status()).isEqualTo(context.replayFirstStatus());
        JsonNode expected = objectMapper.readTree(context.replayFirstResultBody());
        JsonNode actual = objectMapper.readTree(context.lastResponse().body());
        assertThat(actual).isEqualTo(expected);
    }

    @Then("the request is {outcome}")
    public void requestOutcomeIs(String outcome) {
        assertThat(context.lastResponse()).isNotNull();
        int status = context.lastResponse().status();
        switch (outcome) {
            case "accepted" -> assertThat(status)
                    .as("Expected 2xx for accepted outcome, got body: %s", context.lastResponse().body())
                    .isBetween(200, 202);
            case "unauthenticated" -> responseStatusIs(401);
            case "declined" -> responseStatusIs(402);
            case "forbidden" -> responseStatusIs(403);
            case "rejected as a conflict" -> responseStatusIs(409);
            case "rejected" -> responseStatusIs(422);
            default -> throw new IllegalArgumentException("Unsupported outcome: " + outcome);
        }
    }

    @Then("the response status is {int}")
    public void responseStatusIs(int expectedStatus) {
        assertThat(context.lastResponse()).isNotNull();
        assertThat(context.lastResponse().status())
                .as("Unexpected HTTP status with body: %s", context.lastResponse().body())
                .isEqualTo(expectedStatus);
    }

    @Then("the {resultKind} is {string}")
    public void resultKindIs(String kind, String expectedValue) throws Exception {
        assertThat(kind).isEqualTo("refusal reason");
        responseIsProblemDetailWithType(expectedValue);
    }

    @Then("the response is a problem detail with type {quoted}")
    public void responseIsProblemDetailWithType(String expectedType) throws Exception {
        JsonNode body = objectMapper.readTree(context.lastResponse().body());
        assertThat(body.hasNonNull("type")).isTrue();
        assertThat(body.get("type").asText()).contains(expectedType);
        assertThat(body.get("status").asInt()).isGreaterThanOrEqualTo(400);
    }

    @Then("{presence} event {string} is emitted")
    public void presenceEventEmitted(String presence, String topic) {
        if ("an".equals(presence)) {
            eventPublishedWithCloudEventsHeaders(topic);
        } else if ("no".equals(presence)) {
            noEventPublished(topic);
        } else {
            throw new IllegalArgumentException("Unsupported presence: " + presence);
        }
    }

    @Then("an event {quoted} is published with CloudEvents headers")
    @Then("an event {quoted} is published")
    public void eventPublishedWithCloudEventsHeaders(String topic) {
        List<ConsumerRecord<String, String>> matched = kafkaEventProbe.awaitTopic(topic, Duration.ofSeconds(5));
        assertThat(matched)
                .as("Expected CloudEvent on Kafka topic %s", topic)
                .isNotEmpty();
        KafkaEventProbe.assertCloudEventsHeaders(matched.getLast(), topic);
    }

    @Then("events {string} are emitted in that order")
    @Then("events {quoted} are published in order")
    public void eventsPublishedInOrder(String topicsCsv) {
        List<String> expectedTopics = Arrays.stream(topicsCsv.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .toList();
        List<ConsumerRecord<String, String>> records = kafkaEventProbe.allForScenario(Duration.ofMillis(400));
        List<String> observedTopics = records.stream().map(ConsumerRecord::topic).toList();
        assertThat(observedTopics).containsSubsequence(expectedTopics);
        for (String topic : expectedTopics) {
            ConsumerRecord<String, String> rec = records.stream()
                    .filter(r -> topic.equals(r.topic()))
                    .findFirst()
                    .orElseThrow();
            KafkaEventProbe.assertCloudEventsHeaders(rec, topic);
        }
    }

    @Then("exactly one event {string} is emitted for {string}")
    @Then("exactly one event {quoted} is published for key {quoted}")
    public void exactlyOneEventPublishedForKey(String topic, String key) {
        List<ConsumerRecord<String, String>> records = kafkaEventProbe.allForScenario(Duration.ofMillis(400));
        List<ConsumerRecord<String, String>> matching = records.stream()
                .filter(r -> topic.equals(r.topic()))
                .filter(r -> r.value() != null && r.value().contains("\"" + key + "\""))
                .toList();
        assertThat(matching)
                .as("Expected exactly one %s event for key %s, saw %d", topic, key, matching.size())
                .hasSize(1);
        KafkaEventProbe.assertCloudEventsHeaders(matching.getFirst(), topic);
    }

    @Then("no event {quoted} is published")
    public void noEventPublished(String topic) {
        List<ConsumerRecord<String, String>> records = kafkaEventProbe.allForScenario(Duration.ofMillis(350));
        long count = records.stream().filter(r -> topic.equals(r.topic())).count();
        assertThat(count)
                .as("Expected zero events on topic %s", topic)
                .isZero();
    }

    @Given("{entity} {string} is in state {string}")
    public void entityInState(String entity, String value, String state) throws Exception {
        assertThat(entity).isEqualTo("wallet");
        walletInState(value, state);
    }

    @Given("wallet {quoted} is active")
    public void walletIsActive(String walletId) throws Exception {
        walletInState(walletId, "ACTIVE");
    }

    private void walletInState(String walletId, String state) throws Exception {
        ensureWalletExists("s-1", walletId, "TRY");
        String body = objectMapper.writeValueAsString(
                new com.loanmanagement.acceptance.application.LendContracts.WalletStateRequest(state));
        HttpResult res = client.request(
                "PATCH", baseUrl(), "/api/v1/acceptance/wallets/" + walletId + "/state",
                body, null, context.activeMandateId());
        assertThat(res.status()).isEqualTo(200);
        kafkaEventProbe.resetCursorToEnd();
    }

    @When("repository {string} is verified against contract {string}")
    public void repositoryVerifiedAgainstContract(String repository, String contractPath) {
        ContractVerificationResult result =
                OpenApiContractVerifier.verify(repository, contractPath, requestMappingHandlerMapping);
        context.setLastContractVerification(result);
    }

    @Then("every documented operation conforms to the contract")
    public void everyDocumentedOperationConforms() {
        ContractVerificationResult result = context.lastContractVerification();
        assertThat(result).isNotNull();
        assertThat(result.structuralErrors())
                .as("Contract structural/conformance errors for %s (%s)",
                        result.repository(), result.contractPath())
                .isEmpty();
        assertThat(result.documentedOperations()).isNotEmpty();
        assertThat(result.verifiedLiveOperations()).containsAll(result.documentedOperations());
    }

    @Then("no undocumented operation is exposed")
    public void noUndocumentedOperationExposed() {
        ContractVerificationResult result = context.lastContractVerification();
        assertThat(result).isNotNull();
        assertThat(result.undocumentedExposedOperations())
                .as("Undocumented exposed endpoints for %s (%s)",
                        result.repository(), result.contractPath())
                .isEmpty();
    }

    private void ensureWalletExists(String customerRef, String walletId, String currency) throws Exception {
        HttpResult check = client.request("GET", baseUrl(), "/api/v1/wallets/" + walletId, null, null, null);
        if (check.status() == 404) {
            client.request("PUT", baseUrl(), "/api/v1/acceptance/customers/" + customerRef + "/kyc",
                    "{\"kycPassed\":true}", null, context.activeMandateId());
            String openJson = objectMapper.writeValueAsString(
                    new com.loanmanagement.acceptance.application.LendContracts.OpenWalletRequest(
                            walletId, customerRef, currency));
            HttpResult opened = client.request(
                    "POST", baseUrl(), "/api/v1/wallets",
                    openJson, "idem-open-" + UUID.randomUUID(), context.activeMandateId());
            assertThat(opened.status()).isEqualTo(201);
        }
    }

    private String baseUrl() {
        return "http://localhost:" + port;
    }
}
