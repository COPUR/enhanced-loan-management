package com.loanmanagement.acceptance.steps;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.client.WireMock;
import com.github.tomakehurst.wiremock.http.RequestMethod;
import com.github.tomakehurst.wiremock.matching.RequestPatternBuilder;
import com.loanmanagement.acceptance.domain.TurkishConsumerCreditCalculator;
import com.loanmanagement.acceptance.infrastructure.MutableLendClock;
import com.loanmanagement.acceptance.steps.ParameterTypes.MoneyAmount;
import com.loanmanagement.acceptance.support.Fapi2DpopClient;
import com.loanmanagement.acceptance.support.Fapi2DpopClient.HttpResult;
import com.loanmanagement.acceptance.support.KafkaEventProbe;
import com.loanmanagement.acceptance.support.ScenarioContext;
import com.loanmanagement.acceptance.support.TestcontainersStack;
import com.loanmanagement.bnpl.application.command.CreateBnplPurchaseCommand;
import com.loanmanagement.bnpl.application.command.RunDueCollectionsCommand;
import com.loanmanagement.bnpl.domain.model.BnplFundingRail;
import io.cucumber.java.en.Given;
import io.cucumber.java.en.Then;
import io.cucumber.java.en.When;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

public class LnJ4BnplSteps {

    private static final LocalDate FIRST_DUE_DATE = LocalDate.of(2027, 1, 5);
    private static final Instant FIRST_DUE_INSTANT = Instant.parse("2027-01-05T09:00:00Z");

    @LocalServerPort
    private int port;

    @Autowired
    private Fapi2DpopClient client;

    @Autowired
    private ScenarioContext context;

    @Autowired
    private KafkaEventProbe kafkaEventProbe;

    @Autowired
    private MutableLendClock businessClock;

    @Autowired
    private ObjectMapper objectMapper;

    @Then("exactly one event {string} is emitted for the purchase")
    public void exactlyOneEventEmittedForPurchase(String topic) throws Exception {
        String purchaseId = context.lastBnplPurchaseId();
        assertThat(purchaseId)
                .as("Expected active BNPL purchaseId in ScenarioContext before asserting %s", topic)
                .isNotBlank();
        List<ConsumerRecord<String, String>> records = kafkaEventProbe.allForScenario(Duration.ofMillis(400));
        List<ConsumerRecord<String, String>> matching = new ArrayList<>();
        for (ConsumerRecord<String, String> record : records) {
            if (!topic.equals(record.topic()) || record.value() == null) {
                continue;
            }
            JsonNode payload = objectMapper.readTree(record.value());
            if (purchaseId.equals(payload.path("purchaseId").asText())) {
                matching.add(record);
            }
        }
        assertThat(matching)
                .as("Expected exactly one %s event for purchaseId %s, saw %d",
                        topic, purchaseId, matching.size())
                .hasSize(1);
        KafkaEventProbe.assertCloudEventsHeaders(matching.getFirst(), topic);
    }

    @Then("the available BNPL limit of shopper {string} is {money}")
    public void availableBnplLimitOfShopperIs(String shopper, MoneyAmount expected) throws Exception {
        String limitId = context.lastBnplLimitId();
        assertThat(limitId).as("Expected lastBnplLimitId in ScenarioContext").isNotBlank();
        HttpResult res = client.request("GET", baseUrl(), "/api/v1/bnpl/limits/" + limitId, null, null, null);
        assertThat(res.status())
                .as("Expected 200 from GET /api/v1/bnpl/limits/%s, got %d: %s", limitId, res.status(), res.body())
                .isEqualTo(200);
        JsonNode json = objectMapper.readTree(res.body());
        assertThat(json.path("customerRef").asText()).isEqualTo(shopper);
        long expectedMinor = TurkishConsumerCreditCalculator.parseMinorUnits(expected.amountStr());
        assertThat(json.path("currency").asText()).isEqualTo(expected.currency());
        assertThat(json.path("availableMinorUnits").asLong()).isEqualTo(expectedMinor);
    }

    @Given("the BNPL collection for the first due date has run")
    public void bnplCollectionForFirstDueDateHasRun() throws Exception {
        HttpResult res = runFirstDueCollectionSweep();
        assertThat(res.status())
                .as("Initial BNPL collection sweep failed: %d %s", res.status(), res.body())
                .isEqualTo(200);
        JsonNode json = objectMapper.readTree(res.body());
        assertThat(json.path("collectedCount").asInt()).isGreaterThanOrEqualTo(1);
    }

    @When("the BNPL collection for the first due date runs again")
    public void bnplCollectionForFirstDueDateRunsAgain() throws Exception {
        HttpResult res = runFirstDueCollectionSweep();
        assertThat(res.status())
                .as("Re-run BNPL collection sweep failed: %d %s", res.status(), res.body())
                .isEqualTo(200);
        context.setLastRequest("POST", "/api/v1/bnpl/collections/run", null, null, res);
    }

    @Then("the card of shopper {string} is charged once for instalment {int}")
    public void cardOfShopperChargedOnceForInstalment(String shopper, int instalmentNumber) throws Exception {
        String purchaseId = context.lastBnplPurchaseId();
        assertThat(purchaseId).isNotBlank();
        JsonNode purchase = fetchPurchase(purchaseId);
        JsonNode inst = findInstalment(purchase, instalmentNumber);
        assertThat(inst.path("status").asText()).isEqualTo("COLLECTED");

        int wireMockCount = TestcontainersStack.WIREMOCK.countRequestsMatching(
                        RequestPatternBuilder.newRequestPattern(
                                        RequestMethod.POST, WireMock.urlPathMatching("/funding/collect/.*"))
                                .withRequestBody(WireMock.containing("\"purchaseId\":\"" + purchaseId + "\""))
                                .withRequestBody(WireMock.containing("\"instalmentNumber\":" + instalmentNumber))
                                .build())
                .getCount();
        assertThat(wireMockCount)
                .as("Expected funding rail to be charged exactly once for shopper %s purchase %s instalment %d",
                        shopper, purchaseId, instalmentNumber)
                .isEqualTo(1);
    }

    @Then("instalment {int} of the purchase is in dunning")
    public void instalmentOfPurchaseIsInDunning(int instalmentNumber) throws Exception {
        String purchaseId = context.lastBnplPurchaseId();
        assertThat(purchaseId).isNotBlank();
        JsonNode purchase = fetchPurchase(purchaseId);
        JsonNode inst = findInstalment(purchase, instalmentNumber);
        assertThat(inst.path("status").asText()).isIn("RETRY_PENDING", "DUNNING");
        assertThat(inst.path("retryAttempt").asInt()).isGreaterThanOrEqualTo(1);
    }

    @Given("instalment {int} of the purchase of shopper {string} is in dunning")
    public void instalmentOfPurchaseOfShopperIsInDunning(int instalmentNumber, String shopper) throws Exception {
        JsonNode fixtures = loadFixtures();
        String declinedCard = fixtures.path("declinedCardRef").asText("card-declined-j4-1");
        long purchaseMinor = fixtures.path("purchaseMinorUnits").asLong(120_000L);
        int instalmentsCount = fixtures.path("instalmentsCount").asInt(6);
        String currency = fixtures.path("currency").asText("TRY");

        TestcontainersStack.stubFundingDeclined(declinedCard);
        context.setBnplFundingRef(declinedCard);
        LocalDate purchaseDate = businessClock.instant().atZone(ZoneOffset.UTC).toLocalDate();
        String body = objectMapper.writeValueAsString(new CreateBnplPurchaseCommand(
                context.lastBnplLimitId(),
                "ORD-DUN-J4-" + UUID.randomUUID().toString().substring(0, 6),
                purchaseMinor,
                currency,
                instalmentsCount,
                BnplFundingRail.SAVED_CARD,
                declinedCard,
                purchaseDate));
        HttpResult purRes = client.request(
                "POST", baseUrl(), "/api/v1/bnpl/purchases", body,
                "idem-j4-pur-" + UUID.randomUUID(), context.activeMandateId());
        assertThat(purRes.status()).isEqualTo(201);
        String purchaseId = objectMapper.readTree(purRes.body()).get("purchaseId").asText();
        context.setLastBnplPurchaseId(purchaseId);
        context.setLastBnplPurchaseFundingRef(declinedCard);

        HttpResult sweepRes = runFirstDueCollectionSweep();
        assertThat(sweepRes.status()).isEqualTo(200);

        JsonNode purchase = fetchPurchase(purchaseId);
        JsonNode inst = findInstalment(purchase, instalmentNumber);
        assertThat(inst.path("status").asText()).isIn("RETRY_PENDING", "DUNNING");
        assertThat(inst.path("retryAttempt").asInt()).isGreaterThanOrEqualTo(1);
        kafkaEventProbe.resetCursorToEnd();
    }

    @When("shopper {string} adds a valid card and the dunning retry runs")
    public void shopperAddsValidCardAndDunningRetryRuns(String shopper) throws Exception {
        JsonNode fixtures = loadFixtures();
        String validCard = fixtures.path("validRetryCardRef").asText("card-valid-j4-retry-1");
        String purchaseId = context.lastBnplPurchaseId();
        assertThat(purchaseId).isNotBlank();

        String patchBody = objectMapper.writeValueAsString(
                new UpdateFundingSourcePayload("SAVED_CARD", validCard));
        HttpResult patchRes = client.request(
                "PATCH",
                baseUrl(),
                "/api/v1/bnpl/purchases/" + purchaseId + "/funding-source",
                patchBody,
                "idem-j4-card-" + UUID.randomUUID(),
                context.activeMandateId());
        assertThat(patchRes.status())
                .as("Expected 200 OK updating funding source for shopper %s purchase %s, got %d: %s",
                        shopper, purchaseId, patchRes.status(), patchRes.body())
                .isEqualTo(200);
        context.setLastBnplPurchaseFundingRef(validCard);

        HttpResult retryRes = client.request(
                "POST",
                baseUrl(),
                "/api/v1/bnpl/purchases/" + purchaseId + "/dunning/retry",
                "{}",
                "idem-j4-retry-" + UUID.randomUUID(),
                context.activeMandateId());
        assertThat(retryRes.status())
                .as("Expected 200 OK running dunning retry for purchase %s, got %d: %s",
                        purchaseId, retryRes.status(), retryRes.body())
                .isEqualTo(200);
        context.setLastRequest("POST", "/api/v1/bnpl/purchases/" + purchaseId + "/dunning/retry", "{}", null, retryRes);
        kafkaEventProbe.drainNow();
    }

    @Then("instalment {int} of the purchase is no longer in dunning")
    public void instalmentOfPurchaseIsNoLongerInDunning(int instalmentNumber) throws Exception {
        String purchaseId = context.lastBnplPurchaseId();
        assertThat(purchaseId).isNotBlank();
        JsonNode purchase = fetchPurchase(purchaseId);
        JsonNode inst = findInstalment(purchase, instalmentNumber);
        assertThat(inst.path("status").asText()).isEqualTo("COLLECTED");
    }

    private HttpResult runFirstDueCollectionSweep() throws Exception {
        businessClock.set(FIRST_DUE_INSTANT);
        String body = objectMapper.writeValueAsString(new RunDueCollectionsCommand(FIRST_DUE_DATE));
        HttpResult res = client.request(
                "POST",
                baseUrl(),
                "/api/v1/bnpl/collections/run",
                body,
                "idem-j4-col-" + UUID.randomUUID(),
                context.activeMandateId());
        kafkaEventProbe.drainNow();
        return res;
    }

    private JsonNode fetchPurchase(String purchaseId) throws Exception {
        HttpResult res = client.request(
                "GET", baseUrl(), "/api/v1/bnpl/purchases/" + purchaseId, null, null, null);
        assertThat(res.status())
                .as("Expected 200 OK from GET /api/v1/bnpl/purchases/%s, got %d: %s",
                        purchaseId, res.status(), res.body())
                .isEqualTo(200);
        return objectMapper.readTree(res.body());
    }

    private static JsonNode findInstalment(JsonNode purchase, int instalmentNumber) {
        for (JsonNode inst : purchase.path("schedule")) {
            if (inst.path("instalmentNumber").asInt() == instalmentNumber) {
                return inst;
            }
        }
        throw new AssertionError("Instalment " + instalmentNumber + " missing from purchase " + purchase);
    }

    private JsonNode loadFixtures() throws Exception {
        for (Path candidate : List.of(
                Path.of("docs/evidence/lend-proof/ln-j4-bnpl-fixtures.json"),
                Path.of("../docs/evidence/lend-proof/ln-j4-bnpl-fixtures.json"))) {
            if (Files.exists(candidate)) {
                return objectMapper.readTree(Files.readString(candidate));
            }
        }
        throw new IllegalStateException("Unable to locate docs/evidence/lend-proof/ln-j4-bnpl-fixtures.json");
    }

    private String baseUrl() {
        return "http://localhost:" + port;
    }

    private record UpdateFundingSourcePayload(String fundingRail, String fundingRef) {
    }
}
