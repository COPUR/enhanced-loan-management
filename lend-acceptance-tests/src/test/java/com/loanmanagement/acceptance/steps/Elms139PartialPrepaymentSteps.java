package com.loanmanagement.acceptance.steps;

import com.loanmanagement.runtime.prepayment.InMemoryLoanPrepaymentStore;
import com.loanmanagement.runtime.prepayment.LoanScheduleRecord;
import com.loanmanagement.runtime.prepayment.PartialPrepaymentService;
import com.loanmanagement.runtime.prepayment.PrepaymentResult;
import com.loanmanagement.runtime.prepayment.ReamortizedInstalment;
import io.cucumber.java.en.And;
import io.cucumber.java.en.Given;
import io.cucumber.java.en.Then;
import io.cucumber.java.en.When;
import jakarta.persistence.OptimisticLockException;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Executable Cucumber step definitions for ELMS-139 partial loan prepayment and
 * remaining instalment re-amortization (10_elms_139_partial_prepayment_reamortization.feature).
 */
public class Elms139PartialPrepaymentSteps {

    private UUID primaryTenantId;
    private UUID foreignTenantId;
    private String loanId;
    private InMemoryLoanPrepaymentStore store;
    private PartialPrepaymentService service;
    private PrepaymentResult lastResult;
    private Throwable staleVersionError;
    private Throwable crossTenantError;
    private int outboxCountBeforeRejection;

    @Given("an active tenant-scoped loan with remaining principal {bigdecimal} TRY, {int} remaining instalments, and version {long}")
    public void seedActiveTenantLoan(BigDecimal principal, int instalments, long version) {
        this.primaryTenantId = UUID.randomUUID();
        this.foreignTenantId = UUID.randomUUID();
        this.loanId = "LN-139-BDD-" + primaryTenantId.toString().substring(0, 8);
        this.store = new InMemoryLoanPrepaymentStore();
        this.service = new PartialPrepaymentService(store);
        this.lastResult = null;
        LoanScheduleRecord seeded = store.seedLoan(
                primaryTenantId,
                loanId,
                principal,
                new BigDecimal("0.1200"),
                instalments,
                LocalDate.of(2027, 2, 15));
        assertThat(seeded.version()).isEqualTo(version);
    }

    @When("a partial prepayment of {bigdecimal} TRY is applied with expected version {long}")
    public void applyPartialPrepayment(BigDecimal amount, long expectedVersion) {
        this.lastResult = service.applyPartialPrepayment(
                primaryTenantId,
                loanId,
                amount,
                expectedVersion,
                "bdd-prepay-" + expectedVersion);
    }

    @Then("the remaining principal is reduced to {bigdecimal} TRY and version increments to {long}")
    public void verifyRemainingPrincipalAndVersion(BigDecimal expectedPrincipal, long expectedVersion) {
        assertThat(lastResult).isNotNull();
        assertThat(lastResult.remainingPrincipal()).isEqualByComparingTo(expectedPrincipal);
        assertThat(lastResult.newVersion()).isEqualTo(expectedVersion);
    }

    @And("the {int} remaining instalments are re-amortized using exact BigDecimal semantics summing to the new total")
    public void verifyReamortizedSchedule(int expectedInstalments) {
        assertThat(lastResult.schedule()).hasSize(expectedInstalments);
        BigDecimal sumPrincipal = lastResult.schedule().stream()
                .map(ReamortizedInstalment::principalAmount)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        assertThat(sumPrincipal).isEqualByComparingTo(lastResult.remainingPrincipal());
        for (ReamortizedInstalment line : lastResult.schedule()) {
            assertThat(line.totalAmount()).isEqualByComparingTo(line.principalAmount().add(line.interestAmount()));
        }
    }

    @And("outbox event {string} is persisted atomically in the same transaction")
    public void verifyOutboxEventPersisted(String expectedEventType) {
        assertThat(lastResult.outboxEventType()).isEqualTo(expectedEventType);
        assertThat(store.outboxEventsForTenant(primaryTenantId))
                .hasSize(1)
                .allSatisfy(evt -> {
                    assertThat(evt.eventType()).isEqualTo(expectedEventType);
                    assertThat(evt.aggregateId()).isEqualTo(loanId);
                    assertThat(evt.tenantId()).isEqualTo(primaryTenantId);
                });
    }

    @Given("an active tenant-scoped loan at version {long}")
    public void seedLoanAtVersion(long targetVersion) {
        this.primaryTenantId = UUID.randomUUID();
        this.foreignTenantId = UUID.randomUUID();
        this.loanId = "LN-139-REJ-" + primaryTenantId.toString().substring(0, 8);
        this.store = new InMemoryLoanPrepaymentStore();
        this.service = new PartialPrepaymentService(store);
        store.seedLoan(
                primaryTenantId,
                loanId,
                new BigDecimal("10000.00"),
                new BigDecimal("0.1200"),
                12,
                LocalDate.of(2027, 2, 15));
        for (long v = 1L; v < targetVersion; v++) {
            service.applyPartialPrepayment(primaryTenantId, loanId, new BigDecimal("500.00"), v, "bdd-seed-" + v);
        }
        this.outboxCountBeforeRejection = store.outboxEventsForTenant(primaryTenantId).size();
        assertThat(store.findByTenantAndLoanId(primaryTenantId, loanId).orElseThrow().version())
                .isEqualTo(targetVersion);
    }

    @When("a partial prepayment is submitted with stale version {long} or a different tenant_id")
    public void submitStaleVersionAndCrossTenantPrepayments(long staleVersion) {
        this.staleVersionError = null;
        this.crossTenantError = null;
        try {
            service.applyPartialPrepayment(
                    primaryTenantId, loanId, new BigDecimal("1000.00"), staleVersion, "bdd-stale");
        } catch (Throwable ex) {
            this.staleVersionError = ex;
        }
        long currentVersion = store.findByTenantAndLoanId(primaryTenantId, loanId).orElseThrow().version();
        try {
            service.applyPartialPrepayment(
                    foreignTenantId, loanId, new BigDecimal("1000.00"), currentVersion, "bdd-xtenant");
        } catch (Throwable ex) {
            this.crossTenantError = ex;
        }
    }

    @Then("the request is rejected with OptimisticLockException or tenant isolation violation")
    public void verifyStaleAndCrossTenantRejections() {
        assertThat(staleVersionError).isInstanceOf(OptimisticLockException.class);
        assertThat(crossTenantError).isInstanceOf(SecurityException.class);
    }

    @And("no schedule update or outbox event is persisted")
    public void verifyNoScheduleOrOutboxMutation() {
        LoanScheduleRecord current = store.findByTenantAndLoanId(primaryTenantId, loanId).orElseThrow();
        assertThat(current.version()).isEqualTo(2L);
        assertThat(current.remainingPrincipal()).isEqualByComparingTo("9500.00");
        assertThat(store.outboxEventsForTenant(primaryTenantId)).hasSize(outboxCountBeforeRejection);
        assertThat(store.outboxEventsForTenant(foreignTenantId)).isEmpty();
    }
}
