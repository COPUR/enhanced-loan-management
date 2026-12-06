package com.loanmanagement.acceptance.steps;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.loanmanagement.acceptance.support.Fapi2DpopClient;
import com.loanmanagement.acceptance.support.Fapi2DpopClient.HttpResult;
import com.loanmanagement.acceptance.support.KafkaEventProbe;
import com.loanmanagement.acceptance.support.LoanOfferBuilder;
import com.loanmanagement.acceptance.support.ScenarioContext;
import io.cucumber.java.Before;
import io.cucumber.java.en.Given;
import io.cucumber.java.en.Then;
import io.cucumber.java.en.When;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

public class LnJ3CompSteps {

    private static final Pattern OFFER_ACCEPT_PATH_PATTERN = Pattern.compile(".*/offers/([^/]+)/accept$");
    private static final Set<String> ACTIVE_LOAN_STATUSES = Set.of("ACTIVE", "DISBURSED", "DELINQUENT");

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

    @Before("@LN-J3-COMP")
    public void seedBankAliasesForLnJ3Comp() {
        context.bankAliasByOfferBankCode().put("GARANTI", "bank-a");
        context.bankAliasByOfferBankCode().put("YAPI_KREDI", "bank-b");
    }

    @Then("exactly one event {string} is emitted for the accepted offer")
    public void exactlyOneEventEmittedForAcceptedOffer(String topic) throws Exception {
        String acceptedOfferId = extractAcceptedOfferId(context.lastHttpPath());
        List<ConsumerRecord<String, String>> records = kafkaEventProbe.allForScenario(Duration.ofMillis(400));
        List<ConsumerRecord<String, String>> matching = new ArrayList<>();
        for (ConsumerRecord<String, String> record : records) {
            if (!topic.equals(record.topic()) || record.value() == null) {
                continue;
            }
            JsonNode payload = objectMapper.readTree(record.value());
            if (acceptedOfferId.equals(payload.path("offerId").asText())) {
                matching.add(record);
            }
        }
        assertThat(matching)
                .as("Expected exactly one %s event for accepted offer %s, saw %d",
                        topic, acceptedOfferId, matching.size())
                .hasSize(1);
        ConsumerRecord<String, String> event = matching.getFirst();
        KafkaEventProbe.assertCloudEventsHeaders(event, topic);
        JsonNode payload = objectMapper.readTree(event.value());
        assertThat(payload.path("compensationRef").asText()).isNotBlank();
    }

    @Then("no loan is active for shopper {string}")
    public void noLoanIsActiveForShopper(String shopper) throws Exception {
        String encodedCustomerRef = URLEncoder.encode(shopper, StandardCharsets.UTF_8);
        HttpResult res = client.request(
                "GET", baseUrl(), "/api/v1/loans?customerRef=" + encodedCustomerRef, null, null, null);
        assertThat(res.status())
                .as("Expected 200 OK from GET /api/v1/loans?customerRef=%s, got %d: %s",
                        shopper, res.status(), res.body())
                .isEqualTo(200);
        JsonNode root = objectMapper.readTree(res.body());
        JsonNode items = root.isArray() ? root : root.path("items");
        assertThat(items.isArray())
                .as("Expected JSON array or items array from GET /api/v1/loans?customerRef=%s, got %s",
                        shopper, res.body())
                .isTrue();
        List<JsonNode> activeLoans = new ArrayList<>();
        for (JsonNode loan : items) {
            String customerRef = loan.path("customerRef").asText("");
            String status = loan.path("status").asText("").toUpperCase(Locale.ROOT);
            if ((customerRef.isEmpty() || shopper.equals(customerRef)) && ACTIVE_LOAN_STATUSES.contains(status)) {
                activeLoans.add(loan);
            }
        }
        assertThat(activeLoans)
                .as("Expected 0 active loans for shopper %s, found %s", shopper, activeLoans)
                .isEmpty();
    }

    @Given("shopper {string} has accepted the offer from {string} and it was compensated")
    public void shopperHasAcceptedOfferAndItWasCompensated(String shopper, String bankAlias) throws Exception {
        String reqId = context.lastOfferRequestId();
        assertThat(reqId).as("Offer request ID for shopper %s", shopper).isNotBlank();
        String offerId = context.offerIdsByBankAlias().get(bankAlias);
        assertThat(offerId).as("Offer ID for bank %s", bankAlias).isNotBlank();

        String path = "/api/v1/loan-marketplace/offer-requests/" + reqId + "/offers/" + offerId + "/accept";
        String idemKey = "idem-comp-acc-" + UUID.randomUUID();
        String body = objectMapper.writeValueAsString(
                LoanOfferBuilder.anOfferRequest().withApproverRef("human-" + shopper).buildAcceptCommand());

        HttpResult res = client.request("POST", baseUrl(), path, body, idemKey, context.activeMandateId());
        assertThat(res.status())
                .as("Expected 422 compensation outcome on closed wallet, got %d: %s", res.status(), res.body())
                .isEqualTo(422);
        JsonNode problem = objectMapper.readTree(res.body());
        assertThat(problem.path("code").asText()).isEqualTo("WALLET_CREDIT_FAILED_COMPENSATED");

        context.setLastRequest("POST", path, body, idemKey, res);
        context.rememberReplayBaseline(res.status(), res.body());
        kafkaEventProbe.drainNow();
        kafkaEventProbe.resetCursorToEnd();
    }

    @When("the same acceptance request is retried")
    public void sameAcceptanceRequestIsRetried() {
        assertThat(context.lastHttpMethod()).isEqualTo("POST");
        assertThat(context.lastHttpPath()).isNotBlank();
        assertThat(context.lastIdempotencyKey()).isNotBlank();

        HttpResult res = client.request(
                context.lastHttpMethod(),
                baseUrl(),
                context.lastHttpPath(),
                context.lastHttpBody(),
                context.lastIdempotencyKey(),
                context.activeMandateId());
        context.setLastRequest(
                context.lastHttpMethod(),
                context.lastHttpPath(),
                context.lastHttpBody(),
                context.lastIdempotencyKey(),
                res);
        kafkaEventProbe.drainNow();
    }

    @Then("loan {string} keeps its outstanding balance")
    public void loanKeepsItsOutstandingBalance(String loanId) throws Exception {
        HttpResult res = client.request("GET", baseUrl(), "/api/v1/loans/" + loanId, null, null, null);
        assertThat(res.status())
                .as("Expected 200 OK from GET /api/v1/loans/%s, got %d: %s", loanId, res.status(), res.body())
                .isEqualTo(200);
        JsonNode json = objectMapper.readTree(res.body());
        assertThat(json.path("outstandingMinor").asLong())
                .as("Loan %s outstandingMinor should remain unchanged", loanId)
                .isEqualTo(context.expectedLoanRepaymentMinor());
        assertThat(json.path("status").asText())
                .as("Loan %s should not transition to FULLY_PAID on refused overpayment", loanId)
                .isNotEqualTo("FULLY_PAID");
    }

    private static String extractAcceptedOfferId(String path) {
        assertThat(path).as("Last HTTP path for accepted offer").isNotBlank();
        Matcher matcher = OFFER_ACCEPT_PATH_PATTERN.matcher(path);
        assertThat(matcher.matches())
                .as("Expected offer accept path .../offers/{offerId}/accept, got %s", path)
                .isTrue();
        return matcher.group(1);
    }

    private String baseUrl() {
        return "http://localhost:" + port;
    }
}
