package com.loanmanagement.acceptance.steps;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.loanmanagement.acceptance.application.LendContracts.CheckoutPaymentRequest;
import com.loanmanagement.acceptance.application.LendContracts.CreateDisclosureRequest;
import com.loanmanagement.acceptance.application.LendContracts.DisburseLoanRequest;
import com.loanmanagement.acceptance.application.LendContracts.LoanPaymentRequest;
import com.loanmanagement.acceptance.application.LendContracts.PreContractDisclosureResponse;
import com.loanmanagement.acceptance.application.LendContracts.RefundWalletRequest;
import com.loanmanagement.acceptance.application.LendContracts.StandaloneAcceptOfferRequest;
import com.loanmanagement.acceptance.application.LendCoreService;
import com.loanmanagement.acceptance.domain.TurkishConsumerCreditCalculator;
import com.loanmanagement.acceptance.infrastructure.MutableLendClock;
import com.loanmanagement.acceptance.steps.ParameterTypes.MoneyAmount;
import com.loanmanagement.acceptance.support.Fapi2DpopClient;
import com.loanmanagement.acceptance.support.Fapi2DpopClient.HttpResult;
import com.loanmanagement.acceptance.support.KafkaEventProbe;
import com.loanmanagement.acceptance.support.LoanOfferBuilder;
import com.loanmanagement.acceptance.support.ScenarioContext;
import com.loanmanagement.acceptance.support.TestcontainersStack;
import com.loanmanagement.acceptance.support.WalletBuilder;
import com.loanmanagement.bnpl.application.command.AssignBnplLimitCommand;
import com.loanmanagement.bnpl.application.command.CreateBnplPurchaseCommand;
import com.loanmanagement.bnpl.application.command.RunDueCollectionsCommand;
import com.loanmanagement.bnpl.domain.model.BnplFundingRail;
import io.cucumber.java.en.Given;
import io.cucumber.java.en.Then;
import io.cucumber.java.en.When;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

public class LendSteps {

    @LocalServerPort
    private int port;

    @Autowired
    private Fapi2DpopClient client;

    @Autowired
    private ScenarioContext context;

    @Autowired
    private KafkaEventProbe kafkaEventProbe;

    @Autowired
    private LendCoreService lendCoreService;

    @Autowired
    private MutableLendClock businessClock;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private ObjectMapper objectMapper;

    private boolean actedInScenario = false;
    private boolean balanceSeededInScenario = false;
    private String lastScenarioShopper = "s-1";
    private String lastScenarioWalletId = "WL-1";
    private long lastAcceptedLoanMinor = 0L;
    private long walletBalanceBeforeAcceptMinor = 0L;
    private String lastAcceptPath;
    private String lastAcceptBody;
    private String lastAcceptIdemKey;

    @io.cucumber.java.Before
    public void resetActFlag() {
        actedInScenario = false;
        balanceSeededInScenario = false;
        lastScenarioShopper = "s-1";
        lastScenarioWalletId = "WL-1";
        lastAcceptedLoanMinor = 0L;
        walletBalanceBeforeAcceptMinor = 0L;
        lastAcceptPath = null;
        lastAcceptBody = null;
        lastAcceptIdemKey = null;
    }

    @When("shopper {string} {opens} wallet {string}")
    public void shopperOpensWallet(String shopper, String verb, String walletId) throws Exception {
        shopperOpensWallet(shopper, walletId);
    }

    private void shopperOpensWallet(String shopper, String walletId) throws Exception {
        actedInScenario = true;
        String idemKey = "idem-open-" + UUID.randomUUID();
        String path = "/api/v1/wallets";
        String body = objectMapper.writeValueAsString(
                WalletBuilder.aWallet().withCustomerRef(shopper).withWalletId(walletId).buildOpenRequest());
        HttpResult res = client.request("POST", baseUrl(), path, body, idemKey, context.activeMandateId());
        context.setLastRequest("POST", path, body, idemKey, res);
        context.putWalletId(walletId, walletId);
        kafkaEventProbe.drainNow();
    }

    @Given("shopper {string} owns wallet {string}")
    @Given("shopper {quoted} owns active wallet {quoted}")
    public void shopperOwnsActiveWallet(String shopper, String walletId) throws Exception {
        lastScenarioShopper = shopper;
        lastScenarioWalletId = walletId;
        ensureCustomerKyc(shopper, true);
        ensureWalletOpened(shopper, walletId, "TRY");
        kafkaEventProbe.resetCursorToEnd();
    }

    @Given("wallet {string} has a balance of {money}")
    public void walletHasBalance(String walletId, MoneyAmount money) throws Exception {
        walletHasBalance(walletId, money.amountStr(), money.currency());
    }

    @Given("wallet {quoted} has a balance of {quoted} {word}")
    public void walletHasBalance(String walletId, String amountStr, String currency) throws Exception {
        long expectedMinor = TurkishConsumerCreditCalculator.parseMinorUnits(amountStr);
        if (!actedInScenario) {
            ensureCustomerKyc("s-1", true);
            ensureWalletOpened("s-1", walletId, currency);
            lendCoreService.setWalletBalance(walletId, expectedMinor, currency);
            balanceSeededInScenario = true;
            kafkaEventProbe.resetCursorToEnd();
            return;
        }
        HttpResult res = client.request("GET", baseUrl(), "/api/v1/wallets/" + walletId, null, null, null);
        assertThat(res.status()).isEqualTo(200);
        JsonNode json = objectMapper.readTree(res.body());
        assertThat(json.get("balanceMinorUnits").asLong()).isEqualTo(expectedMinor);
        assertThat(json.get("currency").asText()).isEqualTo(currency);
    }

    @When("shopper {string} {topsUp} wallet {string} with {money} by card as top-up {string}")
    public void shopperTopsUpWalletV11(
            String shopper,
            String verb,
            String walletId,
            MoneyAmount money,
            String idempotencyKey) throws Exception {
        shopperTopsUpWallet(shopper, walletId, money.amountStr(), money.currency(), idempotencyKey);
    }

    @When("shopper {quoted} tops up wallet {quoted} with {quoted} {word} by card with idempotency key {quoted}")
    public void shopperTopsUpWallet(
            String shopper,
            String walletId,
            String amountStr,
            String currency,
            String idempotencyKey) throws Exception {
        ensureCustomerKyc(shopper, true);
        boolean newlyOpened = ensureWalletOpened(shopper, walletId, currency);
        if (newlyOpened) {
            kafkaEventProbe.resetCursorToEnd();
        }
        actedInScenario = true;
        long amountMinor = TurkishConsumerCreditCalculator.parseMinorUnits(amountStr);
        String path = "/api/v1/wallets/" + walletId + "/top-ups";
        String body = objectMapper.writeValueAsString(
                WalletBuilder.aWallet()
                        .withCustomerRef(shopper)
                        .withWalletId(walletId)
                        .withCurrency(currency)
                        .withInitialTopUpMinorUnits(amountMinor)
                        .withIdempotencyKey(idempotencyKey)
                        .buildTopUpRequest());
        HttpResult res = client.request("POST", baseUrl(), path, body, idempotencyKey, context.activeMandateId());
        assertThat(res.status()).isEqualTo(200);
        context.setLastRequest("POST", path, body, idempotencyKey, res);
        context.rememberReplayBaseline(res.status(), res.body());
        kafkaEventProbe.drainNow();
    }

    @When("shopper {string} {pays} {money} at checkout from wallet {string} for order {string}")
    public void shopperPaysAtCheckoutV11(
            String shopper,
            String verb,
            MoneyAmount money,
            String walletId,
            String orderId) throws Exception {
        shopperPaysAtCheckout(shopper, money.amountStr(), money.currency(), walletId, orderId);
    }

    @When("shopper {quoted} pays {quoted} {word} at checkout from wallet {quoted} for order {quoted}")
    public void shopperPaysAtCheckout(
            String shopper,
            String amountStr,
            String currency,
            String walletId,
            String orderId) throws Exception {
        long amountMinor = TurkishConsumerCreditCalculator.parseMinorUnits(amountStr);
        if (!actedInScenario && !balanceSeededInScenario) {
            ensureCustomerKyc(shopper, true);
            ensureWalletOpened(shopper, walletId, currency);
            lendCoreService.setWalletBalance(walletId, amountMinor + 50_000L, currency);
            kafkaEventProbe.resetCursorToEnd();
        }
        actedInScenario = true;
        String idemKey = "idem-pay-" + UUID.randomUUID();
        String path = "/api/v1/wallets/" + walletId + "/checkout-payments";
        String body = objectMapper.writeValueAsString(new CheckoutPaymentRequest(orderId, amountMinor, currency));
        HttpResult res = client.request("POST", baseUrl(), path, body, idemKey, context.activeMandateId());
        context.setLastRequest("POST", path, body, idemKey, res);
        kafkaEventProbe.drainNow();
    }

    @When("the merchant refunds order {string} to wallet {string}")
    public void merchantRefundsOrder(String orderId, String walletId) throws Exception {
        actedInScenario = true;
        String idemKey = "idem-refund-" + UUID.randomUUID();
        String path = "/api/v1/wallets/" + walletId + "/refunds";
        String body = objectMapper.writeValueAsString(
                new RefundWalletRequest(orderId, 0L, "TRY", "Merchant full refund for " + orderId));
        HttpResult res = client.request("POST", baseUrl(), path, body, idemKey, context.activeMandateId());
        assertThat(res.status()).isEqualTo(200);
        context.setLastRequest("POST", path, body, idemKey, res);
        kafkaEventProbe.drainNow();
    }

    @When("the merchant refunds {money} of order {string} to wallet {string}")
    public void merchantRefundsSpecificAmountV11(MoneyAmount money, String orderId, String walletId) throws Exception {
        merchantRefundsSpecificAmount(money.amountStr(), money.currency(), orderId, walletId);
    }

    @When("the merchant refunds {quoted} {word} of order {quoted} to wallet {quoted}")
    public void merchantRefundsSpecificAmount(
            String amountStr,
            String currency,
            String orderId,
            String walletId) throws Exception {
        actedInScenario = true;
        long amountMinor = TurkishConsumerCreditCalculator.parseMinorUnits(amountStr);
        String idemKey = "idem-refund-" + UUID.randomUUID();
        String path = "/api/v1/wallets/" + walletId + "/refunds";
        String body = objectMapper.writeValueAsString(
                new RefundWalletRequest(orderId, amountMinor, currency, "Merchant partial/excess check " + orderId));
        HttpResult res = client.request("POST", baseUrl(), path, body, idemKey, context.activeMandateId());
        context.setLastRequest("POST", path, body, idemKey, res);
        kafkaEventProbe.drainNow();
    }

    @Given("partner banks {string} are onboarded")
    public void partnerBanksOnboarded(String banksCsv) {
        TestcontainersStack.resetWireMockDefaults();
        List<String> banks = Arrays.stream(banksCsv.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .toList();
        if (!banks.contains("bank-c")) {
            TestcontainersStack.stubUnonboardedPartnerBank("ISBANK");
        }
        context.bankAliasByOfferBankCode().clear();
        if (banks.contains("bank-a")) {
            context.bankAliasByOfferBankCode().put("GARANTI", "bank-a");
        }
        if (banks.contains("bank-b")) {
            context.bankAliasByOfferBankCode().put("YAPI_KREDI", "bank-b");
        }
    }

    @When("shopper {string} {requests} loan offers for {money} over {int} months {withWithout} data-sharing consent")
    public void shopperRequestsLoanOffersV11(
            String shopper,
            String verb,
            MoneyAmount money,
            int termMonths,
            String consentMode) throws Exception {
        actedInScenario = true;
        requestLoanOffers(shopper, money.amountStr(), money.currency(), termMonths, "with".equals(consentMode));
    }

    @When("shopper {quoted} requests loan offers for {quoted} {word} over {int} months with data-sharing consent")
    public void shopperRequestsLoanOffersWithConsent(
            String shopper,
            String amountStr,
            String currency,
            int termMonths) throws Exception {
        actedInScenario = true;
        requestLoanOffers(shopper, amountStr, currency, termMonths, true);
    }

    @When("shopper {quoted} requests loan offers for {quoted} {word} over {int} months without data-sharing consent")
    public void shopperRequestsLoanOffersWithoutConsent(
            String shopper,
            String amountStr,
            String currency,
            int termMonths) throws Exception {
        actedInScenario = true;
        requestLoanOffers(shopper, amountStr, currency, termMonths, false);
    }

    @Given("shopper {string} has received loan offers {int} days ago")
    @Given("shopper {quoted} received offers {int} days ago")
    public void shopperReceivedOffersDaysAgo(String shopper, int daysAgo) throws Exception {
        businessClock.rewind(Duration.ofDays(daysAgo));
        requestLoanOffers(shopper, "20000.00", "TRY", 12, true);
        assertThat(context.lastResponse().status()).isEqualTo(201);
        businessClock.reset();
        kafkaEventProbe.resetCursorToEnd();
    }

    @When("the {job} runs")
    public void namedJobRuns(String job) throws Exception {
        switch (job) {
            case "offer expiry check" -> offerExpiryJobRuns();
            case "BNPL collection for the first due date" -> bnplCollectionRunExecutesOnFirstDueDate();
            default -> throw new IllegalArgumentException("Unsupported LEND job: " + job);
        }
    }

    @When("the offer expiry job runs")
    public void offerExpiryJobRuns() {
        actedInScenario = true;
        String idemKey = "idem-expire-" + UUID.randomUUID();
        String path = "/api/v1/loan-marketplace/offer-requests/expire";
        HttpResult res = client.request("POST", baseUrl(), path, "{}", idemKey, context.activeMandateId());
        assertThat(res.status()).isEqualTo(200);
        context.setLastRequest("POST", path, "{}", idemKey, res);
        kafkaEventProbe.drainNow();
    }

    @Then("offers from {string} have been received")
    @Then("offers from {quoted} are received")
    public void offersFromBanksAreReceived(String banksCsv) {
        List<String> expectedBanks = Arrays.stream(banksCsv.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .toList();
        assertThat(context.offerIdsByBankAlias().keySet()).containsAll(expectedBanks);
    }

    @When("shopper {string} {accepts} the offer from {string}")
    public void shopperAcceptsOfferFromBankV11(String shopper, String verb, String bankAlias) throws Exception {
        shopperAcceptsOfferFromBank(shopper, bankAlias);
    }

    @Given("shopper {string} has active data-sharing consent and an APR, BSMV, and KKDF disclosure on record")
    public void shopperHasConsentAndDisclosureOnRecord(String shopper) throws Exception {
        lastScenarioShopper = shopper;
        ensureCustomerKyc(shopper, true);
        ensureWalletOpened(shopper, lastScenarioWalletId, "TRY");
        HttpResult walletRes = client.request("GET", baseUrl(), "/api/v1/wallets/" + lastScenarioWalletId, null, null, null);
        assertThat(walletRes.status()).isEqualTo(200);
        walletBalanceBeforeAcceptMinor = objectMapper.readTree(walletRes.body()).get("balanceMinorUnits").asLong();
        kafkaEventProbe.resetCursorToEnd();
    }

    @When("shopper {string} requests loan offers for {double} TRY over {int} months and accepts the best offer")
    public void shopperRequestsOffersAndAcceptsBest(String shopper, Double amountTry, int termMonths) throws Exception {
        actedInScenario = true;
        lastScenarioShopper = shopper;
        String amountStr = java.math.BigDecimal.valueOf(amountTry)
                .setScale(2, java.math.RoundingMode.HALF_UP)
                .toPlainString();
        long amountMinor = Math.round(amountTry * 100.0);

        requestLoanOffers(shopper, amountStr, "TRY", termMonths, true);
        assertThat(context.lastResponse().status()).isEqualTo(201);
        JsonNode sessionJson = objectMapper.readTree(context.lastResponse().body());
        JsonNode offers = sessionJson.get("offers");
        assertThat(offers.isArray()).isTrue();
        assertThat(offers.size()).isGreaterThanOrEqualTo(2);

        JsonNode bestOffer = offers.get(0);
        String bestOfferId = bestOffer.get("offerId").asText();
        int monthlyRateBps = Math.max(1, (int) Math.round(bestOffer.get("nominalAnnualRateBps").asInt() / 12.0));
        assertThat(bestOffer.get("taxBreakdown").get("effectiveAnnualAprBps").asInt()).isPositive();
        assertThat(bestOffer.get("taxBreakdown").get("bsmvMinorUnits").asLong()).isPositive();
        assertThat(bestOffer.get("taxBreakdown").get("kkdfMinorUnits").asLong()).isPositive();

        String discBody = objectMapper.writeValueAsString(new CreateDisclosureRequest(
                shopper, bestOfferId, amountMinor, monthlyRateBps, termMonths, "TRY"));
        HttpResult discRes = client.request(
                "POST", baseUrl(), "/api/v1/credit-compliance/disclosures",
                discBody, "idem-j2-disc-" + UUID.randomUUID(), context.activeMandateId());
        assertThat(discRes.status()).isEqualTo(201);

        lastAcceptPath = "/api/v1/loan-marketplace/offer-requests/" + sessionJson.get("requestId").asText()
                + "/offers/" + bestOfferId + "/accept";
        lastAcceptIdemKey = "idem-j2-acc-" + UUID.randomUUID();
        lastAcceptBody = objectMapper.writeValueAsString(
                LoanOfferBuilder.anOfferRequest().withApproverRef("human-" + shopper).buildAcceptCommand());
        HttpResult acceptRes = client.request(
                "POST", baseUrl(), lastAcceptPath, lastAcceptBody, lastAcceptIdemKey, context.activeMandateId());
        assertThat(acceptRes.status()).isEqualTo(200);
        lastAcceptedLoanMinor = amountMinor;
        context.setLastRequest("POST", lastAcceptPath, lastAcceptBody, lastAcceptIdemKey, acceptRes);
        kafkaEventProbe.drainNow();
    }

    @Then("wallet {string} is credited once for the accepted loan amount")
    public void walletCreditedOnceForAcceptedLoan(String walletId) throws Exception {
        long expectedBalance = walletBalanceBeforeAcceptMinor + lastAcceptedLoanMinor;
        HttpResult firstCheck = client.request("GET", baseUrl(), "/api/v1/wallets/" + walletId, null, null, null);
        assertThat(firstCheck.status()).isEqualTo(200);
        assertThat(objectMapper.readTree(firstCheck.body()).get("balanceMinorUnits").asLong()).isEqualTo(expectedBalance);

        HttpResult replayRes = client.request(
                "POST", baseUrl(), lastAcceptPath, lastAcceptBody, lastAcceptIdemKey, context.activeMandateId());
        assertThat(replayRes.status()).isEqualTo(200);

        HttpResult afterReplayCheck = client.request("GET", baseUrl(), "/api/v1/wallets/" + walletId, null, null, null);
        assertThat(afterReplayCheck.status()).isEqualTo(200);
        assertThat(objectMapper.readTree(afterReplayCheck.body()).get("balanceMinorUnits").asLong()).isEqualTo(expectedBalance);
    }

    @Then("an offer older than {int} days is refused when acceptance is attempted")
    public void offerOlderThanDaysRefused(int days) throws Exception {
        businessClock.rewind(Duration.ofDays(days + 1L));
        requestLoanOffers(lastScenarioShopper, "20000.00", "TRY", 12, true);
        assertThat(context.lastResponse().status()).isEqualTo(201);
        JsonNode expiredSession = objectMapper.readTree(context.lastResponse().body());
        String expiredReqId = expiredSession.get("requestId").asText();
        String expiredOfferId = expiredSession.get("offers").get(0).get("offerId").asText();
        businessClock.reset();

        String expiredPath = "/api/v1/loan-marketplace/offer-requests/" + expiredReqId + "/offers/" + expiredOfferId + "/accept";
        String body = objectMapper.writeValueAsString(
                LoanOfferBuilder.anOfferRequest().withApproverRef("human-" + lastScenarioShopper).buildAcceptCommand());
        HttpResult res = client.request(
                "POST", baseUrl(), expiredPath, body, "idem-j2-exp-" + UUID.randomUUID(), context.activeMandateId());
        assertThat(res.status()).isEqualTo(409);
    }

    @Then("a loan offer request without data-sharing consent is refused")
    public void loanOfferRequestWithoutConsentRefused() throws Exception {
        requestLoanOffers(lastScenarioShopper, "20000.00", "TRY", 12, false);
        assertThat(context.lastResponse().status()).isEqualTo(403);
        assertThat(context.lastResponse().body()).contains("CONSENT_REQUIRED");
    }

    private void shopperAcceptsOfferFromBank(String shopper, String bankAlias) throws Exception {
        actedInScenario = true;
        if (context.lastOfferRequestId() == null || !context.offerIdsByBankAlias().containsKey(bankAlias)) {
            requestLoanOffers(shopper, "20000.00", "TRY", 12, true);
            assertThat(context.lastResponse().status())
                    .as("Offer request response body: %s", context.lastResponse().body())
                    .isEqualTo(201);
        }
        String reqId = context.lastOfferRequestId();
        String offerId = context.offerIdsByBankAlias().get(bankAlias);
        assertThat(offerId).as("Offer ID for bank %s", bankAlias).isNotBlank();
        String path = "/api/v1/loan-marketplace/offer-requests/" + reqId + "/offers/" + offerId + "/accept";
        String idemKey = "idem-accept-" + UUID.randomUUID();
        String body = objectMapper.writeValueAsString(
                LoanOfferBuilder.anOfferRequest().withApproverRef("human-" + shopper).buildAcceptCommand());
        HttpResult res = client.request("POST", baseUrl(), path, body, idemKey, context.activeMandateId());
        context.setLastRequest("POST", path, body, idemKey, res);
        kafkaEventProbe.drainNow();
    }

    @Then("the offer from {string} can no longer be accepted")
    public void offerCanNoLongerBeAccepted(String bankAlias) throws Exception {
        acceptingOfferRejectedWithStatus(bankAlias, 409);
    }

    @Then("accepting the offer from {quoted} is rejected with status {int}")
    public void acceptingOfferRejectedWithStatus(String bankAlias, int expectedStatus) throws Exception {
        String reqId = context.lastOfferRequestId();
        String offerId = context.offerIdsByBankAlias().get(bankAlias);
        String path = "/api/v1/loan-marketplace/offer-requests/" + reqId + "/offers/" + offerId + "/accept";
        String idemKey = "idem-acc-rej-" + UUID.randomUUID();
        String body = objectMapper.writeValueAsString(
                LoanOfferBuilder.anOfferRequest().withApproverRef("human-late").buildAcceptCommand());
        HttpResult res = client.request("POST", baseUrl(), path, body, idemKey, context.activeMandateId());
        assertThat(res.status()).isEqualTo(expectedStatus);
        context.setLastRequest("POST", path, body, idemKey, res);
    }

    @When("a pre-contract disclosure is requested for {money} at a monthly rate of {percent} over {int} months")
    public void disclosureRequestedV11(MoneyAmount money, String ratePercent, int termMonths) throws Exception {
        disclosureRequested(money.amountStr(), money.currency(), ratePercent, termMonths);
    }

    @When("a disclosure is requested for {quoted} {word} at monthly rate {quoted} over {int} months")
    public void disclosureRequested(
            String principalStr,
            String currency,
            String rateStr,
            int termMonths) throws Exception {
        actedInScenario = true;
        long principalMinor = TurkishConsumerCreditCalculator.parseMinorUnits(principalStr);
        int monthlyRateBps = TurkishConsumerCreditCalculator.parseBpsFromPercent(rateStr);
        String idemKey = "idem-disc-" + UUID.randomUUID();
        String path = "/api/v1/credit-compliance/disclosures";
        String body = objectMapper.writeValueAsString(new CreateDisclosureRequest(
                "s-1", null, principalMinor, monthlyRateBps, termMonths, currency));
        HttpResult res = client.request("POST", baseUrl(), path, body, idemKey, context.activeMandateId());
        assertThat(res.status()).isEqualTo(201);
        PreContractDisclosureResponse disclosure = objectMapper.readValue(res.body(), PreContractDisclosureResponse.class);
        context.setLastDisclosure(disclosure);
        context.setLastRequest("POST", path, body, idemKey, res);
        kafkaEventProbe.drainNow();
    }

    @Then("the disclosure shows BSMV, KKDF, total repayment and APR")
    public void disclosureShowsTaxesAndApr() throws Exception {
        PreContractDisclosureResponse d = context.lastDisclosure();
        assertThat(d).isNotNull();
        assertThat(d.bsmvMinor()).isPositive();
        assertThat(d.kkdfMinor()).isPositive();
        assertThat(d.totalRepaymentMinor()).isGreaterThan(d.principalMinor());
        assertThat(d.effectiveAnnualPercentageRateBps()).isGreaterThan(d.nominalMonthlyRateBps() * 12);
        HttpResult fetched = client.request(
                "GET", baseUrl(), "/api/v1/credit-compliance/disclosures/" + d.disclosureId(),
                null, null, null);
        assertThat(fetched.status()).isEqualTo(200);
    }

    @Given("no disclosure exists for offer {string}")
    public void noDisclosureExistsForOffer(String offerId) {
        jdbcTemplate.update("DELETE FROM lend_disclosures WHERE offer_ref = ?", offerId);
    }

    @When("shopper {string} {accepts} offer {string}")
    public void shopperAcceptsStandaloneOfferV11(String shopper, String verb, String offerId) throws Exception {
        shopperAcceptsStandaloneOffer(shopper, offerId);
    }

    private void shopperAcceptsStandaloneOffer(String shopper, String offerId) throws Exception {
        actedInScenario = true;
        String path = "/api/v1/acceptance/offers/" + offerId + "/accept";
        String body = objectMapper.writeValueAsString(
                new StandaloneAcceptOfferRequest(shopper, true, "human-" + shopper));
        HttpResult res = client.request(
                "POST", baseUrl(), path, body, "idem-std-acc-" + UUID.randomUUID(), context.activeMandateId());
        context.setLastRequest("POST", path, body, null, res);
    }

    @Given("loan {string} of {money} over {int} months has been disbursed")
    public void loanIsDisbursedV11(String loanId, MoneyAmount money, int termMonths) throws Exception {
        loanIsDisbursed(loanId, money.amountStr(), money.currency(), termMonths);
    }

    @Given("loan {quoted} of {quoted} {word} over {int} months is disbursed")
    public void loanIsDisbursed(String loanId, String principalStr, String currency, int termMonths) throws Exception {
        long principalMinor = TurkishConsumerCreditCalculator.parseMinorUnits(principalStr);
        String body = objectMapper.writeValueAsString(
                new DisburseLoanRequest(loanId, "s-1", principalMinor, 349, termMonths, currency));
        HttpResult res = client.request(
                "POST", baseUrl(), "/api/v1/acceptance/loans", body,
                "idem-loan-disb-" + UUID.randomUUID(), context.activeMandateId());
        assertThat(res.status()).isEqualTo(201);
        JsonNode json = objectMapper.readTree(res.body());
        context.setLastLoanId(loanId);
        context.setExpectedLoanRepaymentMinor(json.get("totalRepaymentMinor").asLong());
    }

    @When("the borrower views the instalments of loan {string}")
    public void borrowerViewsInstalments(String loanId) {
        actedInScenario = true;
        String path = "/api/v1/loans/" + loanId + "/installments";
        HttpResult res = client.request("GET", baseUrl(), path, null, null, null);
        assertThat(res.status()).isEqualTo(200);
        context.setLastLoanId(loanId);
        context.setLastRequest("GET", path, null, null, res);
    }

    @Then("{int} instalments are listed")
    public void instalmentsListed(int expectedCount) throws Exception {
        JsonNode array = objectMapper.readTree(context.lastResponse().body());
        assertThat(array.isArray()).isTrue();
        assertThat(array.size()).isEqualTo(expectedCount);
    }

    @Then("the instalments sum to the disclosed total repayment")
    public void instalmentsSumToTotalRepayment() throws Exception {
        JsonNode array = objectMapper.readTree(context.lastResponse().body());
        long sum = 0L;
        for (JsonNode item : array) {
            sum = Math.addExact(sum, item.get("amountMinor").asLong());
        }
        assertThat(sum).isEqualTo(context.expectedLoanRepaymentMinor());
    }

    @When("the borrower {pays} off loan {string} in full")
    public void borrowerPaysOffLoanInFullV11(String verb, String loanId) throws Exception {
        borrowerPaysOffLoanInFull(loanId);
    }

    private void borrowerPaysOffLoanInFull(String loanId) throws Exception {
        actedInScenario = true;
        HttpResult loanRes = client.request("GET", baseUrl(), "/api/v1/loans/" + loanId, null, null, null);
        assertThat(loanRes.status()).isEqualTo(200);
        long outstandingMinor = objectMapper.readTree(loanRes.body()).get("outstandingMinor").asLong();
        String path = "/api/v1/loans/" + loanId + "/payments";
        String body = objectMapper.writeValueAsString(new LoanPaymentRequest(outstandingMinor, "TRY"));
        HttpResult res = client.request(
                "POST", baseUrl(), path, body, "idem-payoff-" + UUID.randomUUID(), context.activeMandateId());
        assertThat(res.status()).isEqualTo(200);
        context.setLastRequest("POST", path, body, null, res);
        kafkaEventProbe.drainNow();
    }

    @Then("loan {string} has status {string}")
    public void loanHasStatus(String loanId, String expectedStatus) throws Exception {
        HttpResult res = client.request("GET", baseUrl(), "/api/v1/loans/" + loanId, null, null, null);
        assertThat(res.status()).isEqualTo(200);
        assertThat(objectMapper.readTree(res.body()).get("status").asText()).isEqualTo(expectedStatus);
    }

    @When("the borrower {pays} {money} towards loan {string}")
    public void borrowerPaysAmountTowardsLoanV11(String verb, MoneyAmount money, String loanId) throws Exception {
        borrowerPaysAmountTowardsLoan(money.amountStr(), money.currency(), loanId);
    }

    @When("the borrower pays {quoted} {word} towards loan {quoted}")
    public void borrowerPaysAmountTowardsLoan(String amountStr, String currency, String loanId) throws Exception {
        actedInScenario = true;
        long amountMinor = TurkishConsumerCreditCalculator.parseMinorUnits(amountStr);
        String path = "/api/v1/loans/" + loanId + "/payments";
        String body = objectMapper.writeValueAsString(new LoanPaymentRequest(amountMinor, currency));
        HttpResult res = client.request(
                "POST", baseUrl(), path, body, "idem-loan-pay-" + UUID.randomUUID(), context.activeMandateId());
        context.setLastRequest("POST", path, body, null, res);
    }

    @Given("shopper {string} has a BNPL limit of {money}")
    public void shopperHasBnplLimitV11(String shopper, MoneyAmount money) throws Exception {
        shopperHasBnplLimit(shopper, money.amountStr(), money.currency());
    }

    @Given("shopper {quoted} has a BNPL limit of {quoted} {word}")
    public void shopperHasBnplLimit(String shopper, String amountStr, String currency) throws Exception {
        long limitMinor = TurkishConsumerCreditCalculator.parseMinorUnits(amountStr);
        String path = "/api/v1/bnpl/limits";
        String body = objectMapper.writeValueAsString(
                new AssignBnplLimitCommand(shopper, "MERCH-HB-01", limitMinor, currency, 12, true));
        HttpResult res = client.request(
                "POST", baseUrl(), path, body, "idem-bnpl-lim-" + UUID.randomUUID(), context.activeMandateId());
        assertThat(res.status()).isEqualTo(201);
        String limitId = objectMapper.readTree(res.body()).get("limitId").asText();
        context.setLastBnplLimitId(limitId);
        kafkaEventProbe.resetCursorToEnd();
    }

    @Given("the card of shopper {string} will be declined")
    public void cardOfShopperDeclinesV11(String shopper) throws Exception {
        shoppersCardDeclines();
    }

    @Given("the shopper's card declines")
    public void shoppersCardDeclines() throws Exception {
        if (context.lastBnplPurchaseId() != null && context.lastBnplPurchaseFundingRef() != null) {
            TestcontainersStack.stubFundingDeclined(context.lastBnplPurchaseFundingRef());
            kafkaEventProbe.resetCursorToEnd();
            return;
        }
        String fundingRef = "card-declined-1";
        context.setBnplFundingRef(fundingRef);
        TestcontainersStack.stubFundingDeclined(fundingRef);
        LocalDate purchaseDate = businessClock.instant().atZone(ZoneOffset.UTC).toLocalDate();
        String body = objectMapper.writeValueAsString(new CreateBnplPurchaseCommand(
                context.lastBnplLimitId(),
                "ORD-DUN-" + UUID.randomUUID().toString().substring(0, 6),
                120_000L,
                "TRY",
                6,
                BnplFundingRail.SAVED_CARD,
                fundingRef,
                purchaseDate));
        HttpResult res = client.request(
                "POST", baseUrl(), "/api/v1/bnpl/purchases", body,
                "idem-bnpl-dun-" + UUID.randomUUID(), context.activeMandateId());
        assertThat(res.status()).isEqualTo(201);
        context.setLastBnplPurchaseId(objectMapper.readTree(res.body()).get("purchaseId").asText());
        context.setLastBnplPurchaseFundingRef(fundingRef);
        kafkaEventProbe.resetCursorToEnd();
    }

    @When("shopper {string} {buys} for {money} in {int} instalments on the BNPL limit")
    public void shopperBuysOnBnplLimitV11(
            String shopper,
            String verb,
            MoneyAmount money,
            int instalmentsCount) throws Exception {
        shopperBuysOnBnplLimit(shopper, money.amountStr(), money.currency(), instalmentsCount);
    }

    @When("shopper {quoted} buys for {quoted} {word} in {int} instalments on the BNPL limit")
    public void shopperBuysOnBnplLimit(
            String shopper,
            String amountStr,
            String currency,
            int instalmentsCount) throws Exception {
        actedInScenario = true;
        long amountMinor = TurkishConsumerCreditCalculator.parseMinorUnits(amountStr);
        LocalDate purchaseDate = businessClock.instant().atZone(ZoneOffset.UTC).toLocalDate();
        String path = "/api/v1/bnpl/purchases";
        String body = objectMapper.writeValueAsString(new CreateBnplPurchaseCommand(
                context.lastBnplLimitId(),
                "ORD-BNPL-" + UUID.randomUUID().toString().substring(0, 6),
                amountMinor,
                currency,
                instalmentsCount,
                BnplFundingRail.SAVED_CARD,
                context.bnplFundingRef(),
                purchaseDate));
        HttpResult res = client.request(
                "POST", baseUrl(), path, body, "idem-bnpl-pur-" + UUID.randomUUID(), context.activeMandateId());
        context.setLastRequest("POST", path, body, null, res);
        if (res.status() == 201) {
            context.setLastBnplPurchaseId(objectMapper.readTree(res.body()).get("purchaseId").asText());
            context.setLastBnplPurchaseFundingRef(context.bnplFundingRef());
        }
        kafkaEventProbe.drainNow();
    }

    @When("the BNPL collection run executes on the first due date")
    public void bnplCollectionRunExecutesOnFirstDueDate() throws Exception {
        actedInScenario = true;
        LocalDate firstDueDate = LocalDate.of(2027, 1, 5);
        businessClock.set(Instant.parse("2027-01-05T09:00:00Z"));
        String path = "/api/v1/bnpl/collections/run";
        String body = objectMapper.writeValueAsString(new RunDueCollectionsCommand(firstDueDate));
        HttpResult res = client.request(
                "POST", baseUrl(), path, body, "idem-bnpl-col-" + UUID.randomUUID(), context.activeMandateId());
        assertThat(res.status()).isEqualTo(200);
        context.setLastRequest("POST", path, body, null, res);
        kafkaEventProbe.drainNow();
    }

    private void requestLoanOffers(
            String shopper,
            String amountStr,
            String currency,
            int termMonths,
            boolean consentGranted) throws Exception {
        long amountMinor = TurkishConsumerCreditCalculator.parseMinorUnits(amountStr);
        String idemKey = "idem-mkt-" + UUID.randomUUID();
        String path = "/api/v1/loan-marketplace/offer-requests";
        String body = objectMapper.writeValueAsString(
                LoanOfferBuilder.anOfferRequest()
                        .withCustomerRef(shopper)
                        .withWalletId(lastScenarioWalletId)
                        .withPrincipalMinorUnits(amountMinor)
                        .withCurrency(currency)
                        .withTermMonths(termMonths)
                        .withConsentGranted(consentGranted)
                        .buildCreateCommand());
        HttpResult res = client.request("POST", baseUrl(), path, body, idemKey, context.activeMandateId());
        context.setLastRequest("POST", path, body, idemKey, res);
        if (res.status() == 201) {
            JsonNode json = objectMapper.readTree(res.body());
            context.setLastOfferRequestId(json.get("requestId").asText());
            context.offerIdsByBankAlias().clear();
            for (JsonNode offer : json.get("offers")) {
                String code = offer.get("bankCode").asText();
                String alias = context.bankAliasByOfferBankCode().getOrDefault(code, code);
                context.offerIdsByBankAlias().put(alias, offer.get("offerId").asText());
            }
        }
        kafkaEventProbe.drainNow();
    }

    private void ensureCustomerKyc(String customerRef, boolean passed) {
        HttpResult res = client.request(
                "PUT", baseUrl(), "/api/v1/acceptance/customers/" + customerRef + "/kyc",
                "{\"kycPassed\":" + passed + "}", null, context.activeMandateId());
        assertThat(res.status()).isEqualTo(204);
    }

    private boolean ensureWalletOpened(String customerRef, String walletId, String currency) throws Exception {
        HttpResult get = client.request("GET", baseUrl(), "/api/v1/wallets/" + walletId, null, null, null);
        if (get.status() == 200) {
            return false;
        }
        String body = objectMapper.writeValueAsString(
                WalletBuilder.aWallet()
                        .withCustomerRef(customerRef)
                        .withWalletId(walletId)
                        .withCurrency(currency)
                        .buildOpenRequest());
        HttpResult created = client.request(
                "POST", baseUrl(), "/api/v1/wallets",
                body, "idem-ensure-wl-" + UUID.randomUUID(), context.activeMandateId());
        assertThat(created.status()).isEqualTo(201);
        return true;
    }

    private String baseUrl() {
        return "http://localhost:" + port;
    }
}
