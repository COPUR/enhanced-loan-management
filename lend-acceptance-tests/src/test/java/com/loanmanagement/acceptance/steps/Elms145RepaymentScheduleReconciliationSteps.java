package com.loanmanagement.acceptance.steps;

import com.loanmanagement.runtime.repayment.InMemoryLoanRepaymentScheduleStore;
import com.loanmanagement.runtime.repayment.LoanRepaymentLedgerRecord;
import com.loanmanagement.runtime.repayment.LoanRepaymentReconciliationService;
import com.loanmanagement.runtime.repayment.RepaymentAllocationReceipt;
import com.loanmanagement.runtime.repayment.RepaymentAllocationRequest;
import com.loanmanagement.runtime.repayment.RepaymentBalanceDriftException;
import com.loanmanagement.runtime.repayment.RepaymentOutboxEvent;
import com.loanmanagement.runtime.repayment.RepaymentScheduleStatus;
import com.loanmanagement.runtime.repayment.ScheduleInstallmentRecord;
import com.loanmanagement.runtime.repayment.ScheduleReconciliationReport;
import io.cucumber.java.en.Given;
import io.cucumber.java.en.Then;
import io.cucumber.java.en.When;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Executable Cucumber step definitions for ELMS-145 loan repayment schedule reconciliation
 * and principal-interest balance guard.
 */
public class Elms145RepaymentScheduleReconciliationSteps {

    private static final UUID TENANT_A = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final Clock FIXED_CLOCK = Clock.fixed(Instant.parse("2026-12-29T23:00:00Z"), ZoneOffset.UTC);

    private InMemoryLoanRepaymentScheduleStore store;
    private LoanRepaymentReconciliationService service;
    private UUID loanId;
    private RepaymentAllocationReceipt firstReceipt;
    private RepaymentAllocationReceipt replayReceipt;
    private RepaymentAllocationRequest overpaymentRequest;
    private Exception capturedException;

    @Given("the LEND service domain follows choreography reference {string}")
    public void theLendServiceDomainFollowsChoreographyReference(String choreographyPath) {
        Path resolved = resolveRepoPath(choreographyPath);
        assertThat(resolved).exists();

        store = new InMemoryLoanRepaymentScheduleStore();
        service = new LoanRepaymentReconciliationService(store, FIXED_CLOCK);
        loanId = UUID.randomUUID();
        firstReceipt = null;
        replayReceipt = null;
        capturedException = null;

        store.seedLoan(new LoanRepaymentLedgerRecord(
                TENANT_A,
                loanId,
                new BigDecimal("10000.00"),
                new BigDecimal("10000.00"),
                new BigDecimal("350.00"),
                "AED",
                RepaymentScheduleStatus.ACTIVE,
                List.of(
                        new ScheduleInstallmentRecord(1, new BigDecimal("5000.00"), new BigDecimal("350.00"), BigDecimal.ZERO, BigDecimal.ZERO, false),
                        new ScheduleInstallmentRecord(2, new BigDecimal("5000.00"), new BigDecimal("175.00"), BigDecimal.ZERO, BigDecimal.ZERO, false)
                ),
                0L
        ));
    }

    @When("a valid domain request for {string} is processed")
    public void aValidDomainRequestForIsProcessed(String cardId) {
        assertThat(cardId).isEqualTo("ELMS-145");
        RepaymentAllocationRequest request = new RepaymentAllocationRequest(
                TENANT_A,
                loanId,
                "idem-cucumber-elms-145-001",
                new BigDecimal("5350.00"),
                "AED",
                0L
        );
        firstReceipt = service.allocateRepayment(request);
        replayReceipt = service.allocateRepayment(request);
    }

    @Then("the operation completes atomically and records an auditable outcome")
    public void theOperationCompletesAtomicallyAndRecordsAnAuditableOutcome() {
        assertThat(firstReceipt).isNotNull();
        assertThat(firstReceipt.replayed()).isFalse();
        assertThat(firstReceipt.interestAllocated()).isEqualByComparingTo("350.00");
        assertThat(firstReceipt.principalAllocated()).isEqualByComparingTo("5000.00");
        assertThat(firstReceipt.remainingPrincipal()).isEqualByComparingTo("5000.00");
        assertThat(firstReceipt.newVersion()).isEqualTo(1L);
        assertThat(firstReceipt.outboxEvent().eventType()).isEqualTo(RepaymentOutboxEvent.EVENT_TYPE);

        assertThat(replayReceipt).isNotNull();
        assertThat(replayReceipt.replayed()).isTrue();
        assertThat(replayReceipt.repaymentId()).isEqualTo(firstReceipt.repaymentId());
        assertThat(store.findOutboxEvents(TENANT_A)).hasSize(1);

        ScheduleReconciliationReport report = service.reconcileSchedule(TENANT_A, loanId);
        assertThat(report.reconciled()).isTrue();
        assertThat(report.negativeBalanceDetected()).isFalse();
        assertThat(report.principalDrift()).isEqualByComparingTo("0.00");
    }

    @Given("a malformed or out-of-policy request for {string}")
    public void aMalformedOrOutOfPolicyRequestFor(String cardId) {
        assertThat(cardId).isEqualTo("ELMS-145");
        store = new InMemoryLoanRepaymentScheduleStore();
        service = new LoanRepaymentReconciliationService(store, FIXED_CLOCK);
        loanId = UUID.randomUUID();
        capturedException = null;

        store.seedLoan(new LoanRepaymentLedgerRecord(
                TENANT_A,
                loanId,
                new BigDecimal("4000.00"),
                new BigDecimal("4000.00"),
                new BigDecimal("100.00"),
                "AED",
                RepaymentScheduleStatus.ACTIVE,
                List.of(
                        new ScheduleInstallmentRecord(1, new BigDecimal("4000.00"), new BigDecimal("100.00"), BigDecimal.ZERO, BigDecimal.ZERO, false)
                ),
                0L
        ));

        overpaymentRequest = new RepaymentAllocationRequest(
                TENANT_A,
                loanId,
                "idem-cucumber-elms-145-overpay",
                new BigDecimal("4100.01"),
                "AED",
                0L
        );
    }

    @When("the LEND domain validates the request")
    public void theLendDomainValidatesTheRequest() {
        try {
            service.allocateRepayment(overpaymentRequest);
        } catch (Exception ex) {
            capturedException = ex;
        }
    }

    @Then("it fails closed with an explicit error and zero state corruption")
    public void itFailsClosedWithAnExplicitErrorAndZeroStateCorruption() {
        assertThat(capturedException)
                .isInstanceOf(RepaymentBalanceDriftException.class)
                .hasMessageContaining("overpayment");

        LoanRepaymentLedgerRecord persisted = store.findLoan(TENANT_A, loanId).orElseThrow();
        assertThat(persisted.remainingPrincipal()).isEqualByComparingTo("4000.00");
        assertThat(persisted.accruedInterest()).isEqualByComparingTo("100.00");
        assertThat(persisted.version()).isEqualTo(0L);
        assertThat(store.findOutboxEvents(TENANT_A)).isEmpty();

        ScheduleReconciliationReport report = service.reconcileSchedule(TENANT_A, loanId);
        assertThat(report.reconciled()).isTrue();
        assertThat(report.negativeBalanceDetected()).isFalse();
    }

    private static Path resolveRepoPath(String relativePath) {
        for (Path root : List.of(Path.of("."), Path.of(".."), Path.of("../.."))) {
            Path candidate = root.resolve(relativePath).normalize();
            if (Files.exists(candidate)) {
                return candidate;
            }
        }
        return Path.of(relativePath);
    }
}
