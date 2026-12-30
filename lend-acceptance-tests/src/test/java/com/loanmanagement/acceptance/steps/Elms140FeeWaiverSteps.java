package com.loanmanagement.acceptance.steps;

import com.loanmanagement.runtime.feewaiver.EarlyRepaymentFeeWaiverService;
import com.loanmanagement.runtime.feewaiver.FeeLedgerRecord;
import com.loanmanagement.runtime.feewaiver.FeeWaiverResult;
import com.loanmanagement.runtime.feewaiver.InMemoryFeeWaiverStore;
import io.cucumber.java.en.And;
import io.cucumber.java.en.Given;
import io.cucumber.java.en.Then;
import io.cucumber.java.en.When;
import jakarta.persistence.OptimisticLockException;

import java.math.BigDecimal;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Executable Cucumber step definitions for ELMS-140 early loan repayment fee calculation
 * and hardship fee waiver governance (11_elms_140_early_repayment_fee_waiver.feature).
 */
public class Elms140FeeWaiverSteps {

    private UUID primaryTenantId;
    private UUID foreignTenantId;
    private String loanId;
    private InMemoryFeeWaiverStore store;
    private EarlyRepaymentFeeWaiverService service;
    private FeeWaiverResult lastResult;
    private Throwable limitError;
    private Throwable roleError;
    private Throwable staleVersionError;
    private Throwable crossTenantError;

    @Given("an active tenant-scoped loan with early repayment fee {bigdecimal} TRY and tenant waiver limit {bigdecimal} TRY")
    public void seedLoanFeeLedger(BigDecimal feeAmount, BigDecimal waiverLimit) {
        this.primaryTenantId = UUID.randomUUID();
        this.foreignTenantId = UUID.randomUUID();
        this.loanId = "LN-140-BDD-" + primaryTenantId.toString().substring(0, 8);
        this.store = new InMemoryFeeWaiverStore();
        this.service = new EarlyRepaymentFeeWaiverService(store);
        this.lastResult = null;
        BigDecimal computedFee = service.calculateEarlyRepaymentFee(new BigDecimal("22500.00"), new BigDecimal("0.0200"));
        assertThat(computedFee).isEqualByComparingTo(feeAmount);
        FeeLedgerRecord seeded = store.seedFeeLedger(primaryTenantId, loanId, feeAmount, waiverLimit);
        assertThat(seeded.version()).isEqualTo(1L);
    }

    @When("an authorized officer submits a hardship fee waiver for {bigdecimal} TRY with expected version {long}")
    public void submitAuthorizedHardshipWaiver(BigDecimal waiverAmount, long expectedVersion) {
        this.lastResult = service.applyHardshipWaiver(
                primaryTenantId,
                loanId,
                waiverAmount,
                "HARDSHIP_MEDICAL",
                "ROLE_WAIVER_APPROVER",
                expectedVersion,
                "bdd-waiver-" + expectedVersion);
    }

    @Then("the fee ledger balance is reduced to {bigdecimal} TRY and version increments to {long}")
    public void verifyFeeLedgerReduced(BigDecimal expectedBalance, long expectedVersion) {
        assertThat(lastResult).isNotNull();
        assertThat(lastResult.remainingFee()).isEqualByComparingTo(expectedBalance);
        assertThat(lastResult.newVersion()).isEqualTo(expectedVersion);
    }

    @And("outbox event {string} is persisted atomically in the same transaction")
    public void verifyFeeWaiverOutboxEvent(String expectedEventType) {
        assertThat(lastResult.outboxEventType()).isEqualTo(expectedEventType);
        assertThat(store.outboxEventsForTenant(primaryTenantId))
                .hasSize(1)
                .allSatisfy(evt -> {
                    assertThat(evt.eventType()).isEqualTo(expectedEventType);
                    assertThat(evt.aggregateId()).isEqualTo(loanId);
                    assertThat(evt.tenantId()).isEqualTo(primaryTenantId);
                });
    }

    @Given("a tenant waiver limit of {bigdecimal} TRY")
    public void seedTenantWaiverLimit(BigDecimal waiverLimit) {
        this.primaryTenantId = UUID.randomUUID();
        this.foreignTenantId = UUID.randomUUID();
        this.loanId = "LN-140-REJ-" + primaryTenantId.toString().substring(0, 8);
        this.store = new InMemoryFeeWaiverStore();
        this.service = new EarlyRepaymentFeeWaiverService(store);
        store.seedFeeLedger(primaryTenantId, loanId, new BigDecimal("1500.00"), waiverLimit);
    }

    @When("a waiver exceeds the limit, lacks hardship authorization, uses a stale version, or targets another tenant")
    public void submitInvalidWaivers() {
        this.limitError = catchError(() -> service.applyHardshipWaiver(
                primaryTenantId, loanId, new BigDecimal("1200.00"), "HARDSHIP", "ROLE_WAIVER_APPROVER", 1L, "bdd-lim"));
        this.roleError = catchError(() -> service.applyHardshipWaiver(
                primaryTenantId, loanId, new BigDecimal("500.00"), "HARDSHIP", "ROLE_VIEWER", 1L, "bdd-role"));
        this.staleVersionError = catchError(() -> service.applyHardshipWaiver(
                primaryTenantId, loanId, new BigDecimal("500.00"), "HARDSHIP", "ROLE_WAIVER_APPROVER", 99L, "bdd-stale"));
        this.crossTenantError = catchError(() -> service.applyHardshipWaiver(
                foreignTenantId, loanId, new BigDecimal("500.00"), "HARDSHIP", "ROLE_WAIVER_APPROVER", 1L, "bdd-xtenant"));
    }

    @Then("the request is rejected and no ledger update or outbox event is persisted")
    public void verifyAllInvalidWaiversRejected() {
        assertThat(limitError).isInstanceOf(SecurityException.class);
        assertThat(roleError).isInstanceOf(SecurityException.class);
        assertThat(staleVersionError).isInstanceOf(OptimisticLockException.class);
        assertThat(crossTenantError).isInstanceOf(SecurityException.class);
        FeeLedgerRecord current = store.findByTenantAndLoanId(primaryTenantId, loanId).orElseThrow();
        assertThat(current.outstandingFee()).isEqualByComparingTo("1500.00");
        assertThat(current.version()).isEqualTo(1L);
        assertThat(store.outboxEventsForTenant(primaryTenantId)).isEmpty();
        assertThat(store.outboxEventsForTenant(foreignTenantId)).isEmpty();
    }

    private static Throwable catchError(Runnable action) {
        try {
            action.run();
            return null;
        } catch (Throwable ex) {
            return ex;
        }
    }
}
