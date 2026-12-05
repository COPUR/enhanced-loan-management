package com.loanmanagement.acceptance.steps;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.loanmanagement.acceptance.infrastructure.LendAcceptanceConfig.ResettableBnplLimitRepository;
import com.loanmanagement.acceptance.infrastructure.LendAcceptanceConfig.ResettableBnplPurchaseRepository;
import com.loanmanagement.acceptance.infrastructure.LendAcceptanceConfig.ResettableDisbursementRepository;
import com.loanmanagement.acceptance.infrastructure.LendAcceptanceConfig.ResettableOfferSessionRepository;
import com.loanmanagement.acceptance.infrastructure.LendSchemaInitializer;
import com.loanmanagement.acceptance.infrastructure.MutableLendClock;
import com.loanmanagement.acceptance.support.Fapi2DpopClient;
import com.loanmanagement.acceptance.support.Fapi2DpopClient.HttpResult;
import com.loanmanagement.acceptance.support.KafkaEventProbe;
import com.loanmanagement.acceptance.support.ScenarioContext;
import com.loanmanagement.acceptance.support.TestcontainersStack;
import io.cucumber.java.Before;
import io.cucumber.java.en.Given;
import io.cucumber.java.en.Then;
import io.cucumber.java.en.When;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.jdbc.core.JdbcTemplate;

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
    private MutableLendClock businessClock;

    @Autowired
    private ObjectMapper objectMapper;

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
        businessClock.reset();
        TestcontainersStack.resetWireMockDefaults();
        kafkaEventProbe.resetCursorToEnd();
    }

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

    @Given("customer {quoted} passed KYC")
    public void customerPassedKyc(String customerRef) {
        HttpResult res = client.request(
                "PUT", baseUrl(), "/api/v1/customers/" + customerRef + "/kyc",
                "{\"kycPassed\":true}", null, context.activeMandateId());
        assertThat(res.status()).isEqualTo(204);
    }

    @Given("customer {quoted} failed KYC")
    public void customerFailedKyc(String customerRef) {
        HttpResult res = client.request(
                "PUT", baseUrl(), "/api/v1/customers/" + customerRef + "/kyc",
                "{\"kycPassed\":false}", null, context.activeMandateId());
        assertThat(res.status()).isEqualTo(204);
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

    @Then("the replay returns the original result without a second side effect")
    public void replayReturnsOriginalResult() throws Exception {
        assertThat(context.lastResponse().status()).isEqualTo(context.replayFirstStatus());
        JsonNode expected = objectMapper.readTree(context.replayFirstResultBody());
        JsonNode actual = objectMapper.readTree(context.lastResponse().body());
        assertThat(actual).isEqualTo(expected);
    }

    @Then("the response status is {int}")
    public void responseStatusIs(int expectedStatus) {
        assertThat(context.lastResponse()).isNotNull();
        assertThat(context.lastResponse().status())
                .as("Unexpected HTTP status with body: %s", context.lastResponse().body())
                .isEqualTo(expectedStatus);
    }

    @Then("the response is a problem detail with type {quoted}")
    public void responseIsProblemDetailWithType(String expectedType) throws Exception {
        JsonNode body = objectMapper.readTree(context.lastResponse().body());
        assertThat(body.hasNonNull("type")).isTrue();
        assertThat(body.get("type").asText()).contains(expectedType);
        assertThat(body.get("status").asInt()).isGreaterThanOrEqualTo(400);
    }

    @Then("an event {quoted} is published with CloudEvents headers")
    public void eventPublishedWithCloudEventsHeaders(String topic) {
        List<ConsumerRecord<String, String>> matched = kafkaEventProbe.awaitTopic(topic, Duration.ofSeconds(5));
        assertThat(matched)
                .as("Expected CloudEvent on Kafka topic %s", topic)
                .isNotEmpty();
        KafkaEventProbe.assertCloudEventsHeaders(matched.getLast(), topic);
    }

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

    @Given("wallet {quoted} is in state {quoted}")
    public void walletInState(String walletId, String state) throws Exception {
        ensureWalletExists("s-1", walletId, "TRY");
        String body = objectMapper.writeValueAsString(
                new com.loanmanagement.acceptance.application.LendContracts.WalletStateRequest(state));
        HttpResult res = client.request(
                "PATCH", baseUrl(), "/api/v1/wallets/" + walletId + "/state",
                body, null, context.activeMandateId());
        assertThat(res.status()).isEqualTo(200);
        kafkaEventProbe.resetCursorToEnd();
    }

    private void ensureWalletExists(String customerRef, String walletId, String currency) throws Exception {
        HttpResult check = client.request("GET", baseUrl(), "/api/v1/wallets/" + walletId, null, null, null);
        if (check.status() == 404) {
            client.request("PUT", baseUrl(), "/api/v1/customers/" + customerRef + "/kyc",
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
