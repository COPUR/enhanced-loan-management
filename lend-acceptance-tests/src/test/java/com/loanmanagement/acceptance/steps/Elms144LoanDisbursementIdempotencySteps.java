package com.loanmanagement.acceptance.steps;

import com.loanmanagement.runtime.disbursement.DisbursementLoanRecord;
import com.loanmanagement.runtime.disbursement.DisbursementOutboxEvent;
import com.loanmanagement.runtime.disbursement.DisbursementReceipt;
import com.loanmanagement.runtime.disbursement.DisbursementRequest;
import com.loanmanagement.runtime.disbursement.DisbursementStatus;
import com.loanmanagement.runtime.disbursement.IdempotencyConflictException;
import com.loanmanagement.runtime.disbursement.InMemoryLoanDisbursementStore;
import com.loanmanagement.runtime.disbursement.LedgerReconciliationReport;
import com.loanmanagement.runtime.disbursement.LoanDisbursementIdempotencyService;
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
 * Executable Cucumber step definitions for ELMS-144 loan disbursement idempotency guard
 * and double-entry ledger reconciliation.
 */
public class Elms144LoanDisbursementIdempotencySteps {

    private static final UUID TENANT_A = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final Clock FIXED_CLOCK = Clock.fixed(Instant.parse("2026-12-29T18:00:00Z"), ZoneOffset.UTC);

    private InMemoryLoanDisbursementStore store;
    private LoanDisbursementIdempotencyService service;
    private UUID loanId;
    private DisbursementRequest validRequest;
    private DisbursementRequest invalidOrConflictingRequest;
    private DisbursementReceipt firstReceipt;
    private DisbursementReceipt replayReceipt;
    private Exception capturedException;

    @Given("the LEND service domain follows choreography reference {string}")
    public void theLendServiceDomainFollowsChoreographyReference(String choreographyPath) {
        Path resolved = resolveRepoPath(choreographyPath);
        assertThat(resolved).exists();

        store = new InMemoryLoanDisbursementStore();
        service = new LoanDisbursementIdempotencyService(store, FIXED_CLOCK);
        loanId = UUID.randomUUID();
        capturedException = null;
        firstReceipt = null;
        replayReceipt = null;

        store.seedLoan(new DisbursementLoanRecord(
                TENANT_A,
                loanId,
                DisbursementStatus.APPROVED,
                new BigDecimal("25000.00"),
                "AED",
                0L
        ));
    }

    @When("a valid domain request for {string} is processed")
    public void aValidDomainRequestForIsProcessed(String cardId) {
        assertThat(cardId).isEqualTo("ELMS-144");
        validRequest = new DisbursementRequest(
                TENANT_A,
                loanId,
                "idem-cucumber-" + cardId.toLowerCase() + "-001",
                new BigDecimal("25000.00"),
                "AED",
                "ACCT-BORROWER-CUCUMBER-001",
                "ACCT-TREASURY-CUCUMBER-001",
                0L
        );
        firstReceipt = service.disburse(validRequest);
        replayReceipt = service.disburse(validRequest);
    }

    @Then("the operation completes atomically and records an auditable outcome")
    public void theOperationCompletesAtomicallyAndRecordsAnAuditableOutcome() {
        assertThat(firstReceipt).isNotNull();
        assertThat(firstReceipt.replayed()).isFalse();
        assertThat(firstReceipt.newVersion()).isEqualTo(1L);
        assertThat(firstReceipt.journalEntries()).hasSize(2);
        assertThat(firstReceipt.outboxEvent().eventType()).isEqualTo(DisbursementOutboxEvent.EVENT_TYPE);

        assertThat(replayReceipt).isNotNull();
        assertThat(replayReceipt.replayed()).isTrue();
        assertThat(replayReceipt.disbursementId()).isEqualTo(firstReceipt.disbursementId());
        assertThat(replayReceipt.outboxEvent().eventId()).isEqualTo(firstReceipt.outboxEvent().eventId());

        assertThat(store.findJournalEntries(TENANT_A, loanId)).hasSize(2);
        assertThat(store.findOutboxEvents(TENANT_A)).hasSize(1);

        LedgerReconciliationReport report = service.reconcileDisbursementLedger(TENANT_A, loanId);
        assertThat(report.reconciled()).isTrue();
        assertThat(report.balanced()).isTrue();
        assertThat(report.variance()).isEqualByComparingTo("0.00");
    }

    @Given("a malformed or out-of-policy request for {string}")
    public void aMalformedOrOutOfPolicyRequestFor(String cardId) {
        assertThat(cardId).isEqualTo("ELMS-144");
        store = new InMemoryLoanDisbursementStore();
        service = new LoanDisbursementIdempotencyService(store, FIXED_CLOCK);
        loanId = UUID.randomUUID();
        capturedException = null;

        store.seedLoan(new DisbursementLoanRecord(
                TENANT_A,
                loanId,
                DisbursementStatus.APPROVED,
                new BigDecimal("15000.00"),
                "AED",
                0L
        ));

        firstReceipt = service.disburse(new DisbursementRequest(
                TENANT_A,
                loanId,
                "idem-cucumber-elms-144-guard",
                new BigDecimal("15000.00"),
                "AED",
                "ACCT-BORROWER-LEGIT-001",
                "ACCT-TREASURY-001",
                0L
        ));

        invalidOrConflictingRequest = new DisbursementRequest(
                TENANT_A,
                loanId,
                "idem-cucumber-elms-144-guard",
                new BigDecimal("15000.00"),
                "AED",
                "ACCT-BORROWER-TAMPERED-999",
                "ACCT-TREASURY-001",
                0L
        );
    }

    @When("the LEND domain validates the request")
    public void theLendDomainValidatesTheRequest() {
        try {
            service.disburse(invalidOrConflictingRequest);
        } catch (Exception ex) {
            capturedException = ex;
        }
    }

    @Then("it fails closed with an explicit error and zero state corruption")
    public void itFailsClosedWithAnExplicitErrorAndZeroStateCorruption() {
        assertThat(capturedException)
                .isInstanceOf(IdempotencyConflictException.class)
                .hasMessageContaining("idem-cucumber-elms-144-guard");

        assertThat(store.findJournalEntries(TENANT_A, loanId)).hasSize(2);
        assertThat(store.findOutboxEvents(TENANT_A)).hasSize(1);
        DisbursementLoanRecord persisted = store.findLoan(TENANT_A, loanId).orElseThrow();
        assertThat(persisted.status()).isEqualTo(DisbursementStatus.DISBURSED);
        assertThat(persisted.version()).isEqualTo(1L);

        LedgerReconciliationReport report = service.reconcileDisbursementLedger(TENANT_A, loanId);
        assertThat(report.reconciled()).isTrue();
        assertThat(report.variance()).isEqualByComparingTo("0.00");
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
