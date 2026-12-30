package com.loanmanagement.acceptance.steps;

import com.loanmanagement.runtime.ratediscount.InMemorySalaryTransferRateDiscountStore;
import com.loanmanagement.runtime.ratediscount.LoanRateLedgerRecord;
import com.loanmanagement.runtime.ratediscount.RateDiscountResult;
import com.loanmanagement.runtime.ratediscount.SalaryTransferRateDiscountService;
import io.cucumber.java.en.And;
import io.cucumber.java.en.Given;
import io.cucumber.java.en.Then;
import io.cucumber.java.en.When;
import jakarta.persistence.OptimisticLockException;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Executable Cucumber step definitions for ELMS-141 salary transfer interest rate discount
 * recalculation under PostgreSQL RLS (12_elms_141_salary_transfer_rate_discount.feature).
 */
public class Elms141SalaryTransferRateDiscountSteps {

    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);

    private InMemorySalaryTransferRateDiscountStore store;
    private SalaryTransferRateDiscountService service;
    private Map<String, UUID> tenantIds;
    private Map<String, UUID> loanIds;
    private String activeTenantAlias;
    private String activeLoanAlias;
    private BigDecimal initialAnnualRate;
    private long initialVersion;
    private int minDeposits;
    private BigDecimal minSalary;
    private RateDiscountResult lastResult;
    private Throwable lastError;

    @Given("a multi-tenant PostgreSQL database with RLS enforced via {string}")
    public void initRlsStore(String settingName) {
        assertThat(settingName).isEqualTo("app.current_tenant");
        this.store = new InMemorySalaryTransferRateDiscountStore();
        this.service = new SalaryTransferRateDiscountService(store);
        this.tenantIds = new HashMap<>();
        this.loanIds = new HashMap<>();
        this.lastResult = null;
        this.lastError = null;
    }

    @And("tenant {string} has an active loan {string} with annual interest rate {bigdecimal}% and version {long}")
    public void recordActiveLoanParameters(String tenantAlias, String loanAlias, BigDecimal annualRatePct, long version) {
        this.activeTenantAlias = tenantAlias;
        this.activeLoanAlias = loanAlias;
        this.initialAnnualRate = annualRatePct.divide(HUNDRED, 4, RoundingMode.HALF_EVEN);
        this.initialVersion = version;
        tenantIdFor(tenantAlias);
        loanIdFor(loanAlias);
    }

    @And("the tenant salary transfer policy requires at least {int} consecutive monthly deposits and minimum salary {bigdecimal} AED")
    public void recordPolicyThresholds(int minConsecutiveDeposits, BigDecimal minimumMonthlySalary) {
        this.minDeposits = minConsecutiveDeposits;
        this.minSalary = minimumMonthlySalary;
    }

    @And("the eligible rate margin reduction is {bigdecimal}% with a minimum floor rate of {bigdecimal}%")
    public void seedLoanWithMarginPolicy(BigDecimal discountPct, BigDecimal floorPct) {
        BigDecimal discount = discountPct.divide(HUNDRED, 4, RoundingMode.HALF_EVEN);
        BigDecimal floor = floorPct.divide(HUNDRED, 4, RoundingMode.HALF_EVEN);
        store.seedLoan(new LoanRateLedgerRecord(
                tenantIdFor(activeTenantAlias),
                loanIdFor(activeLoanAlias),
                initialAnnualRate,
                floor,
                minDeposits,
                minSalary,
                discount,
                initialVersion
        ));
    }

    @When("tenant {string} verifies salary transfer for loan {string} with {int} consecutive deposits of {bigdecimal} AED at expected version {long}")
    public void verifySalaryTransferAndApplyDiscount(
            String tenantAlias, String loanAlias, int deposits, BigDecimal salary, long expectedVersion) {
        this.lastError = null;
        this.lastResult = service.applySalaryTransferDiscount(
                tenantIdFor(tenantAlias), loanIdFor(loanAlias), deposits, salary, expectedVersion);
    }

    @When("tenant {string} attempts salary transfer discount for loan {string} with {int} consecutive deposits of {bigdecimal} AED")
    public void attemptSalaryTransferDiscount(String tenantAlias, String loanAlias, int deposits, BigDecimal salary) {
        captureDiscountCall(tenantAlias, loanAlias, deposits, salary, initialVersion);
    }

    @When("tenant {string} submits a salary transfer discount for loan {string} with stale expected version {long}")
    public void submitStaleVersionDiscount(String tenantAlias, String loanAlias, long staleVersion) {
        captureDiscountCall(tenantAlias, loanAlias, minDeposits, minSalary.add(new BigDecimal("1000.00")), staleVersion);
    }

    @When("tenant {string} attempts to apply a salary transfer discount to loan {string} owned by {string}")
    public void attemptCrossTenantDiscount(String callerTenantAlias, String loanAlias, String ownerTenantAlias) {
        assertThat(callerTenantAlias).isNotEqualTo(ownerTenantAlias);
        captureDiscountCall(callerTenantAlias, loanAlias, minDeposits, minSalary.add(new BigDecimal("1000.00")), initialVersion);
    }

    @Then("the loan annual interest rate is reduced to {bigdecimal}% with exact BigDecimal precision")
    public void verifyReducedAnnualRate(BigDecimal expectedRatePct) {
        BigDecimal expected = expectedRatePct.divide(HUNDRED, 4, RoundingMode.HALF_EVEN);
        assertThat(lastError).isNull();
        assertThat(lastResult).isNotNull();
        assertThat(lastResult.newRate()).isEqualByComparingTo(expected);
        LoanRateLedgerRecord persisted = store.findLoan(
                tenantIdFor(activeTenantAlias), loanIdFor(activeLoanAlias)).orElseThrow();
        assertThat(persisted.annualInterestRate()).isEqualByComparingTo(expected);
    }

    @And("the loan ledger version increments to {long}")
    public void verifyLedgerVersionIncremented(long expectedVersion) {
        assertThat(lastResult.newVersion()).isEqualTo(expectedVersion);
        LoanRateLedgerRecord persisted = store.findLoan(
                tenantIdFor(activeTenantAlias), loanIdFor(activeLoanAlias)).orElseThrow();
        assertThat(persisted.version()).isEqualTo(expectedVersion);
    }

    @And("a transactional outbox event {string} is persisted atomically in the same tenant scope")
    public void verifyOutboxEventPersisted(String expectedEventType) {
        UUID tenantId = tenantIdFor(activeTenantAlias);
        UUID loanId = loanIdFor(activeLoanAlias);
        assertThat(lastResult.outboxEvent().eventType()).isEqualTo(expectedEventType);
        assertThat(store.findOutboxEvents(tenantId))
                .hasSize(1)
                .allSatisfy(evt -> {
                    assertThat(evt.eventType()).isEqualTo(expectedEventType);
                    assertThat(evt.tenantId()).isEqualTo(tenantId);
                    assertThat(evt.loanId()).isEqualTo(loanId);
                });
    }

    @Then("the rate discount request is rejected due to insufficient salary deposit frequency")
    public void verifyFrequencyRejection() {
        assertThat(lastError)
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("frequency");
    }

    @Then("the rate discount request is rejected due to salary below minimum threshold")
    public void verifyThresholdRejection() {
        assertThat(lastError)
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("threshold");
    }

    @Then("the request fails with OptimisticLockException")
    public void verifyOptimisticLockRejection() {
        assertThat(lastError).isInstanceOf(OptimisticLockException.class);
    }

    @Then("access is denied under tenant isolation")
    public void verifyCrossTenantDenial() {
        assertThat(lastError)
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("tenant");
    }

    @And("the loan annual interest rate remains {bigdecimal}%")
    public void verifyAnnualRateUnchanged(BigDecimal expectedRatePct) {
        BigDecimal expected = expectedRatePct.divide(HUNDRED, 4, RoundingMode.HALF_EVEN);
        LoanRateLedgerRecord persisted = store.findLoan(
                tenantIdFor(activeTenantAlias), loanIdFor(activeLoanAlias)).orElseThrow();
        assertThat(persisted.annualInterestRate()).isEqualByComparingTo(expected);
    }

    @And("no {string} outbox event is written")
    public void verifyNoOutboxEventWritten(String eventType) {
        for (UUID tenantId : tenantIds.values()) {
            assertThat(store.findOutboxEvents(tenantId))
                    .noneMatch(evt -> eventType.equals(evt.eventType()));
        }
    }

    private void captureDiscountCall(
            String tenantAlias, String loanAlias, int deposits, BigDecimal salary, long expectedVersion) {
        this.lastResult = null;
        this.lastError = null;
        try {
            this.lastResult = service.applySalaryTransferDiscount(
                    tenantIdFor(tenantAlias), loanIdFor(loanAlias), deposits, salary, expectedVersion);
        } catch (Throwable ex) {
            this.lastError = ex;
        }
    }

    private UUID tenantIdFor(String alias) {
        return tenantIds.computeIfAbsent(alias,
                k -> UUID.nameUUIDFromBytes(("elms141-tenant-" + k).getBytes(StandardCharsets.UTF_8)));
    }

    private UUID loanIdFor(String alias) {
        return loanIds.computeIfAbsent(alias,
                k -> UUID.nameUUIDFromBytes(("elms141-loan-" + k).getBytes(StandardCharsets.UTF_8)));
    }
}
